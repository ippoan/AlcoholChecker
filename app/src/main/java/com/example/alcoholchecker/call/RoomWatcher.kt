package com.example.alcoholchecker.call

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.example.alcoholchecker.net.DeviceToken
import com.example.alcoholchecker.net.SIGNALING_URL
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder

class RoomWatcher(private val context: Context) {
    companion object {
        private const val TAG = "RoomWatcher"

        /** Active instance for cross-component access (e.g. IncomingCallActivity) */
        @Volatile
        var activeInstance: RoomWatcher? = null
            private set

        private const val CONNECT_TIMEOUT_MS = 30_000L

        /** 送れなかった「出た」の部屋と、その時刻 (elapsedRealtime) */
        private var pendingAnswer: Pair<String, Long>? = null

        /** この端末が出たことを知らせ、ほかの端末の着信を止める。つながっていなければ、つながった後に 1 回送る */
        fun notifyCallAnswered(roomId: String) {
            val watcher = activeInstance
            if (watcher?.sendCallAnswered(roomId) == true) return
            synchronized(this) { pendingAnswer = roomId to SystemClock.elapsedRealtime() }
            watcher?.reconnectNow()
        }

        /** 1 分を過ぎたら捨てる。ほかの端末も鳴り終わっていて、同じ部屋からのかけ直しを止めてしまうため */
        private fun takePendingAnswer(): String? = synchronized(this) {
            pendingAnswer.also { pendingAnswer = null }
                ?.takeIf { SystemClock.elapsedRealtime() - it.second < CallPolicy.RING_MS }?.first
        }
    }

    private var wsClient: WebSocketClient? = null
    private var knownRooms = setOf<String>()
    private val notifiedRooms = mutableSetOf<String>()
    @Volatile
    private var isRunning = false
    private val handler = Handler(Looper.getMainLooper())
    private val connectAgain = Runnable { connect() }

    /** 何回目の接続か。時間切れで見捨てた接続の応答を無視するため */
    @Volatile
    private var attempt = 0
    private val giveUp = Runnable {
        if (!connecting) return@Runnable
        Log.w(TAG, "Connect timed out")
        attempt++
        wsClient?.close()
        wsClient = null
        connecting = false
        scheduleReconnect()
    }

    // 下の 2 つはメインスレッドだけで触る
    /** 鍵を取り始めてから、つながるか失敗するまで */
    private var connecting = false
    private var failures = 0

    var onNewRoom: ((roomId: String) -> Unit)? = null
    var onRoomAnswered: ((roomId: String) -> Unit)? = null
    var onConnectionStateChanged: ((connected: Boolean) -> Unit)? = null
    @Volatile
    var isConnected = false
        private set

    fun start() {
        // 画面と WatchdogService の両方が持つと、片方が止まったときに動いている方が分からなくなる
        activeInstance?.takeIf { it !== this }?.stop()
        isRunning = true
        activeInstance = this
        handler.post(connectAgain)
    }

    fun stop() {
        isRunning = false
        if (activeInstance === this) activeInstance = null
        handler.removeCallbacksAndMessages(null)
        wsClient?.close()
        wsClient = null
    }

    /** FCM 等の外部トリガーから即座に再接続を要求する (スレッドセーフ) */
    fun reconnectNow() {
        handler.post {
            if (!isRunning || isConnected || connecting) return@post
            Log.d(TAG, "Immediate reconnect requested")
            handler.removeCallbacks(connectAgain)
            failures = 0
            connect()
        }
    }

    private fun connect() {
        if (!isRunning || isConnected || connecting) return

        val prefs = context.getSharedPreferences("device_settings", Context.MODE_PRIVATE)
        val deviceId = prefs.getString("device_id", null)
        if (deviceId.isNullOrEmpty()) {
            Log.w(TAG, "No device_id in SharedPreferences, cannot connect")
            postLog(null, "connect skipped: no device_id in SharedPreferences")
            scheduleReconnect()
            return
        }
        connecting = true
        val current = ++attempt
        handler.postDelayed(giveUp, CONNECT_TIMEOUT_MS)
        // 鍵は 1 時間で切れるので、繋ぐたびに取る (通信するので別スレッド)
        Thread {
            val token = DeviceToken.get(context)
            handler.post {
                when {
                    !isRunning || current != attempt -> Unit
                    token == null -> {
                        connecting = false
                        handler.removeCallbacks(giveUp)
                        Log.w(TAG, "No device token, not connecting")
                        postLog(deviceId, "connect skipped: no device token")
                        scheduleReconnect()
                    }
                    else -> open(deviceId, token, current)
                }
            }
        }.start()
    }

    private fun open(deviceId: String, token: String, current: Int) {
        // 鍵が入るので、この URL はログに出さない
        val wsUrl = SIGNALING_URL.replace("https://", "wss://") +
            "/watch-rooms?device_id=${encode(deviceId)}&token=${encode(token)}"

        Log.d(TAG, "Connecting to watch-rooms")
        postLog(deviceId, "connecting to watch-rooms")

        wsClient = object : WebSocketClient(URI(wsUrl)) {
            override fun onOpen(handshakedata: ServerHandshake?) {
                if (current != attempt) {
                    close()
                    return
                }
                Log.d(TAG, "Connected to watch-rooms")
                postLog(deviceId, "onOpen: connected to watch-rooms")
                isConnected = true
                handler.post {
                    connecting = false
                    failures = 0
                    handler.removeCallbacks(giveUp)
                }
                onConnectionStateChanged?.invoke(true)
                sendSchedule()
                takePendingAnswer()?.let { sendCallAnswered(it) }
            }

            override fun onMessage(message: String?) {
                if (message == null || current != attempt) return
                Log.d(TAG, "Received: $message")
                handleMessage(message)
            }

            override fun onClose(code: Int, reason: String?, remote: Boolean) {
                Log.d(TAG, "Disconnected: code=$code reason=$reason")
                postLog(deviceId, "onClose: code=$code reason=$reason remote=$remote")
                if (current != attempt) return
                // 一度もつながらずに閉じた。鍵が断られたのかもしれないので、次は取り直す
                if (!isConnected) DeviceToken.clearCache()
                isConnected = false
                onConnectionStateChanged?.invoke(false)
                handler.post {
                    connecting = false
                    handler.removeCallbacks(giveUp)
                    scheduleReconnect()
                }
            }

            override fun onError(ex: Exception?) {
                Log.e(TAG, "WebSocket error", ex)
                postLog(deviceId, "onError: ${ex?.javaClass?.simpleName}: ${ex?.message}")
            }
        }.also { it.connect() }
    }

    /** RoomWatcher の挙動を signaling worker (/device-log) に送る (fire-and-forget、診断用)。
     *  observability で「no device_id / connecting / onOpen / onError / onClose」を追える。 */
    private fun postLog(deviceId: String?, message: String) {
        Thread {
            try {
                val url = java.net.URI("$SIGNALING_URL/device-log").toURL()
                val conn = url.openConnection() as java.net.HttpURLConnection
                try {
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.doOutput = true
                    conn.connectTimeout = 5000
                    conn.readTimeout = 5000
                    val body = org.json.JSONObject().apply {
                        put("device_id", deviceId ?: "(none)")
                        put("tag", "RoomWatcher")
                        put("message", message)
                    }
                    conn.outputStream.use { it.write(body.toString().toByteArray()) }
                    conn.responseCode // fire request
                } finally {
                    conn.disconnect()
                }
            } catch (_: Exception) { /* 診断ログ送信の失敗は無視 */ }
        }.start()
    }

    private fun handleMessage(message: String) {
        try {
            val json = JSONObject(message)
            when (json.optString("type")) {
                "rooms_updated" -> {
                    val roomsArray = json.getJSONArray("rooms")
                    val newRooms = mutableSetOf<String>()
                    for (i in 0 until roomsArray.length()) {
                        newRooms.add(roomsArray.getString(i))
                    }

                    val addedRooms = newRooms - knownRooms
                    val removedRooms = knownRooms - newRooms
                    knownRooms = newRooms

                    // Track notified rooms for FCM dedup
                    notifiedRooms.removeAll(removedRooms)
                    IncomingCalls.onRooms(context, newRooms)
                    for (roomId in addedRooms) {
                        Log.d(TAG, "New room detected: $roomId")
                        onNewRoom?.invoke(roomId)
                        // 鳴らした後に入れる。先だと、間に届いた FCM が、まだ無い着信に id と氏名を付けられずに捨てる
                        notifiedRooms.add(roomId)
                    }
                }
                "room_answered" -> {
                    val roomId = json.optString("roomId", "")
                    if (roomId.isNotEmpty()) {
                        Log.d(TAG, "Room answered by another device: $roomId")
                        onRoomAnswered?.invoke(roomId)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse message", e)
        }
    }

    /** Check if a room was already notified via WebSocket (for FCM dedup) */
    fun hasNotifiedRoom(roomId: String): Boolean = roomId in notifiedRooms

    private fun sendCallAnswered(roomId: String): Boolean {
        val client = wsClient
        if (!isConnected || client == null) return false
        return try {
            client.send(JSONObject().put("type", "call_answered").put("roomId", roomId).toString())
            Log.d(TAG, "Sent call_answered: $roomId")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send call_answered", e)
            false
        }
    }

    fun sendSchedule() {
        try {
            val prefs = context.getSharedPreferences("call_settings", Context.MODE_PRIVATE)
            val scheduleJson = prefs.getString("schedule", null) ?: return
            val msg = JSONObject().apply {
                put("type", "set_schedule")
                put("schedule", JSONObject(scheduleJson))
            }
            wsClient?.send(msg.toString())
            Log.d(TAG, "Sent schedule: $msg")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send schedule", e)
        }
    }

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

    private fun scheduleReconnect() {
        if (!isRunning) return
        failures++
        val delayMs = CallPolicy.reconnectDelay(failures)
        Log.d(TAG, "Reconnecting in ${delayMs}ms...")
        handler.removeCallbacks(connectAgain)
        handler.postDelayed(connectAgain, delayMs)
    }
}
