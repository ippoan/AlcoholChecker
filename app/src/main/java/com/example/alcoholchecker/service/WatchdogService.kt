package com.example.alcoholchecker.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.example.alcoholchecker.alarm.SeatAlarm
import com.example.alcoholchecker.call.CallEnd
import com.example.alcoholchecker.call.IncomingCalls
import com.example.alcoholchecker.call.RoomWatcher
import com.example.alcoholchecker.net.DeviceSettings
import com.example.alcoholchecker.net.DeviceToken
import com.example.alcoholchecker.net.EnvironmentStore
import com.example.alcoholchecker.ui.webview.WebViewActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

class WatchdogService : Service() {

    // prod/staging で異なるため EnvironmentStore から動的解決する (Refs ippoan/rust-alc-api#480)。
    private fun apiBase(): String = EnvironmentStore.apiBase(this)

    companion object {
        private const val TAG = "WatchdogService"
        private const val CHANNEL_ID = "watchdog"
        private const val NOTIFICATION_ID = 2002
        private const val CHECK_INTERVAL_MS = 15_000L
        private const val TAKE_OVER_INTERVAL_MS = 5 * 60_000L
        const val ACTION_START_ROOM_WATCHER = "com.example.alcoholchecker.START_ROOM_WATCHER"

        private val lastHeartbeat = AtomicLong(0L)

        fun sendHeartbeat() {
            lastHeartbeat.set(System.currentTimeMillis())
        }
    }

    private val scope = CoroutineScope(Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var watchJob: Job? = null
    private var roomWatcher: RoomWatcher? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        sendHeartbeat()

        val notification = buildNotification()
        startForeground(NOTIFICATION_ID, notification)

        if (watchJob == null) {
            watchJob = scope.launch {
                while (true) {
                    delay(CHECK_INTERVAL_MS)
                    val elapsed = System.currentTimeMillis() - lastHeartbeat.get()
                    val ringing = SeatAlarm.isRinging(this@WatchdogService) || IncomingCalls.isRinging(this@WatchdogService)
                    val hasScreen = WebViewActivity.activeInstance != null
                    if (WatchdogPolicy.shouldKill(elapsed, hasScreen, canOpenFromBackground(this@WatchdogService), ringing)) {
                        Log.e(TAG, "Heartbeat timeout (${elapsed}ms) - killing process")
                        exitProcess(1)
                    }
                    if (hasScreen || RoomWatcher.activeInstance != null) {
                        takeOverAt = null // 次に画面が閉じたら、待たずに引き継ぐ
                    } else if (WatchdogPolicy.isSilent(elapsed)) {
                        takeOverRoomWatcher()
                    }
                }
            }
        }

        // always_on チェック (管理画面から OFF にされた場合は停止)
        val prefs = getSharedPreferences("device_settings", MODE_PRIVATE)
        val cachedAlwaysOn = prefs.getBoolean("always_on", true)

        // START_STICKY再起動時 (intent == null) → アプリ復帰 + RoomWatcher着信待機
        if (intent == null) {
            Log.w(TAG, "Restarted by START_STICKY")
            if (!cachedAlwaysOn) {
                Log.d(TAG, "always_on=false — stopping after START_STICKY restart")
                stopSelf()
                return START_NOT_STICKY
            }
            relaunchActivity()
            startRoomWatcher()
        }

        // FCM から RoomWatcher 起動要求
        if (intent?.action == ACTION_START_ROOM_WATCHER) {
            if (!cachedAlwaysOn) {
                Log.d(TAG, "always_on=false — ignoring FCM RoomWatcher request")
                return START_STICKY
            }
            Log.d(TAG, "RoomWatcher start requested via FCM")
            startRoomWatcher()
        }

        return START_STICKY
    }

    override fun onDestroy() {
        watchJob?.cancel()
        watchJob = null
        roomWatcher?.stop()
        roomWatcher = null
        super.onDestroy()
    }

    private fun relaunchActivity() {
        if (Settings.canDrawOverlays(this)) {
            Log.d(TAG, "SYSTEM_ALERT_WINDOW granted - launching WebViewActivity directly")
            val launchIntent = Intent(this, WebViewActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            startActivity(launchIntent)
        } else {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW not granted - waiting for notification tap or incoming call")
        }
    }

    private var takeOverAt: Long? = null

    /**
     * 画面が閉じられ、着信の待ち受けも一緒に止まっていたら引き継ぐ。落として起き直す端末では起き直しがしていたこと。
     * 設定を取れないことがあるので、間を空けて試す (その間も FCM が来れば始まる)
     */
    private fun takeOverRoomWatcher() {
        if (!getSharedPreferences("device_settings", MODE_PRIVATE).getBoolean("always_on", true)) return
        val now = SystemClock.elapsedRealtime()
        if (takeOverAt?.let { now - it < TAKE_OVER_INTERVAL_MS } == true) return
        takeOverAt = now
        Log.i(TAG, "No screen - taking over RoomWatcher")
        startRoomWatcher()
    }

    private fun startRoomWatcher() {
        // 動いているものが在れば、画面のものでも足さない。自分の古いものは、画面が開いたときに止められている
        if (RoomWatcher.activeInstance != null) return
        val prefs = getSharedPreferences("device_settings", MODE_PRIVATE)
        val deviceId = prefs.getString("device_id", null)
        if (deviceId.isNullOrEmpty()) {
            Log.d(TAG, "No device_id — skipping RoomWatcher")
            return
        }

        // サーバーから設定を取得して判断
        scope.launch {
            try {
                val response = java.net.URL("${apiBase()}/api/devices/settings/$deviceId")
                    .openConnection().let { conn ->
                        conn as java.net.HttpURLConnection
                        conn.connectTimeout = 5000
                        conn.readTimeout = 5000
                        prefs.getString("settings_token", null)
                            ?.takeIf { it.isNotEmpty() }
                            ?.let { conn.setRequestProperty("X-Device-Token", it) }
                        // lockdown 対応: device JWT を Bearer で送る (Refs ippoan/rust-alc-api#480)。
                        // 無いと alc-app 側 createDeviceProxyHandler が rust 直叩き fallback に落ち、
                        // Cloud Run IAM lockdown 後は 403 になる。
                        DeviceToken.get(this@WatchdogService)
                            ?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
                        try {
                            if (conn.responseCode != 200) return@launch
                            conn.inputStream.bufferedReader().readText()
                        } finally {
                            conn.disconnect()
                        }
                    }

                val settings = DeviceSettings.save(this@WatchdogService, response)
                val status = settings.status
                val alwaysOn = settings.alwaysOn

                if (status != "active" || !alwaysOn) {
                    Log.d(TAG, "status=$status always_on=$alwaysOn — stopping service")
                    stopSelf()
                    return@launch
                }

                // 常時接続 (着信ON/OFFはサーバー側 shouldNotify() で制御、テスト着信は常に通る)
                startRoomWatcherInternal()
                Log.d(TAG, "Started RoomWatcher (call_enabled=${settings.callEnabled}, always_on=$alwaysOn, filtering is server-side)")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to fetch settings, fallback: ${e.message}")
                val cachedAlwaysOn = prefs.getBoolean("always_on", true)
                if (!cachedAlwaysOn) {
                    Log.d(TAG, "Offline: cached always_on=false — stopping service")
                    stopSelf()
                    return@launch
                }
                startRoomWatcherInternal()
            }
        }
    }

    /** 画面側の start() と競わないよう、確かめるのと始めるのをメインスレッドで続けて行う */
    private fun startRoomWatcherInternal() = mainHandler.post {
        // watchJob が無い = 待っている間にサービスが終わった
        if (RoomWatcher.activeInstance != null || watchJob == null) return@post
        roomWatcher = RoomWatcher(this).apply {
            onNewRoom = { roomId ->
                Log.d(TAG, "Incoming tenko call: $roomId")
                IncomingCalls.showTenko(this@WatchdogService, roomId, fromList = true)
            }
            onRoomAnswered = { roomId ->
                Log.d(TAG, "Room answered: $roomId → dismissing incoming call if showing")
                IncomingCalls.end(this@WatchdogService, roomId, CallEnd.ANSWERED_ELSEWHERE)
            }
            start()
        }
        Log.d(TAG, "RoomWatcher started from WatchdogService")
    }

    /** WebViewActivityが起動したらService側のRoomWatcherは不要になる */
    fun stopRoomWatcher() {
        roomWatcher?.stop()
        roomWatcher = null
        Log.d(TAG, "RoomWatcher stopped (WebViewActivity took over)")
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "アプリ監視",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "アプリの稼働監視"
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val launchIntent = Intent(this, WebViewActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("アルコールチェッカー稼働中")
            .setContentText("タップして開く")
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }
}
