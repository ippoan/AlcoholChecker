package com.example.alcoholchecker.call

import android.content.Context
import android.os.Handler
import android.os.Looper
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
        var activeInstance: RoomWatcher? = null
            private set
    }

    private var wsClient: WebSocketClient? = null
    private var knownRooms = setOf<String>()
    private val notifiedRooms = mutableSetOf<String>()
    @Volatile
    private var isRunning = false
    private val handler = Handler(Looper.getMainLooper())
    private val connectAgain = Runnable { connect() }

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
        // 鍵は 1 時間で切れるので、繋ぐたびに取る (通信するので別スレッド)
        Thread {
            val token = DeviceToken.get(context)
            handler.post {
                when {
                    !isRunning -> connecting = false
                    token == null -> {
                        connecting = false
                        Log.w(TAG, "No device token, not connecting")
                        postLog(deviceId, "connect skipped: no device token")
                        scheduleReconnect()
                    }
                    else -> open(deviceId, token)
                }
            }
        }.start()
    }

    private fun open(deviceId: String, token: String) {
        // 鍵が入るので、この URL はログに出さない
        val wsUrl = SIGNALING_URL.replace("https://", "wss://") +
            "/watch-rooms?device_id=${encode(deviceId)}&token=${encode(token)}"

        Log.d(TAG, "Connecting to watch-rooms")
        postLog(deviceId, "connecting to watch-rooms")

        wsClient = object : WebSocketClient(URI(wsUrl)) {
            override fun onOpen(handshakedata: ServerHandshake?) {
                Log.d(TAG, "Connected to watch-rooms")
                postLog(deviceId, "onOpen: connected to watch-rooms")
                isConnected = true
                handler.post {
                    connecting = false
                    failures = 0
                }
                onConnectionStateChanged?.invoke(true)
                sendSchedule()
            }

            override fun onMessage(message: String?) {
                message ?: return
                Log.d(TAG, "Received: $message")
                handleMessage(message)
            }

            override fun onClose(code: Int, reason: String?, remote: Boolean) {
                Log.d(TAG, "Disconnected: code=$code reason=$reason")
                postLog(deviceId, "onClose: code=$code reason=$reason remote=$remote")
                // 一度もつながらずに閉じた。鍵が断られたのかもしれないので、次は取り直す
                if (!isConnected) DeviceToken.clearCache()
                isConnected = false
                onConnectionStateChanged?.invoke(false)
                handler.post {
                    connecting = false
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
                    removedRooms.forEach { IncomingCalls.forgetEnded(context, it) }
                    for (roomId in addedRooms) {
                        notifiedRooms.add(roomId)
                        Log.d(TAG, "New room detected: $roomId")
                        onNewRoom?.invoke(roomId)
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

    /** Notify server that this device answered a call, so other devices can dismiss */
    fun notifyCallAnswered(roomId: String) {
        try {
            val msg = JSONObject().apply {
                put("type", "call_answered")
                put("roomId", roomId)
            }
            wsClient?.send(msg.toString())
            Log.d(TAG, "Sent call_answered: $roomId")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send call_answered", e)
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
