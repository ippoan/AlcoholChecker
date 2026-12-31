package com.example.alcoholchecker.fcm

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.example.alcoholchecker.alarm.SeatAlarm
import com.example.alcoholchecker.alarm.SeatAlarmReceipts
import com.example.alcoholchecker.call.CallDelivery
import com.example.alcoholchecker.call.CallEnd
import com.example.alcoholchecker.call.IncomingCalls
import com.example.alcoholchecker.call.RoomWatcher
import com.example.alcoholchecker.net.DeviceSettings
import com.example.alcoholchecker.net.DeviceToken
import com.example.alcoholchecker.net.EnvironmentStore
import com.example.alcoholchecker.service.OtaUpdateService
import com.example.alcoholchecker.service.WatchdogService
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray

class MyFirebaseMessagingService : FirebaseMessagingService() {

    // prod/staging で異なるため EnvironmentStore から動的解決する (Refs ippoan/rust-alc-api#480)。
    private fun apiBase(): String = EnvironmentStore.apiBase(this)

    companion object {
        private const val TAG = "FCMService"
    }

    override fun onNewToken(token: String) {
        Log.d(TAG, "New FCM token: ${token.take(20)}...")
        val prefs = getSharedPreferences("device_settings", MODE_PRIVATE)
        prefs.edit().putString("fcm_token", token).apply()

        val deviceId = prefs.getString("device_id", null)
        if (!deviceId.isNullOrEmpty()) {
            registerTokenWithBackend(deviceId, token)
        }
    }

    private fun priorityOf(message: RemoteMessage): String? = when (message.priority) {
        RemoteMessage.PRIORITY_HIGH -> "high"
        RemoteMessage.PRIORITY_NORMAL -> "normal"
        else -> null
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        Log.w(TAG, "FCM received: type=${data["type"]}")

        // settings_changed は再接続せずに設定変更を処理
        if (data["type"] == "settings_changed") {
            Log.d(TAG, "Settings changed — re-fetching device settings")
            handleSettingsChanged()
            return
        }

        // 席の警報。着信の再接続も 60 秒の鮮度判定も通さない (順序は at で決まる)
        if (data["type"] == "seat_alarm") {
            SeatAlarm.onMessage(this, data, priorityOf(message))
            return
        }

        val deliveryId = data["delivery_id"]?.takeIf { it.isNotEmpty() }
        // 古い・もう鳴っているなどで鳴らさない着信も、「届いた」と、先に鳴った分の結果は知らせる
        if (data["type"] == "test" || data["type"] == "incoming_call") {
            SeatAlarmReceipts.report(
                this, deliveryId, SeatAlarmReceipts.RECEIVED, priorityOf(message), SystemClock.elapsedRealtime(),
            )
            SeatAlarmReceipts.flush(this)
        }
        val delivery = CallDelivery.of(data)
        delivery?.let { IncomingCalls.attachDelivery(this, it) }

        // FCM が届いた = WebSocket が切れている可能性 → 即座に再接続を試行
        val watcher = RoomWatcher.activeInstance
        if (watcher != null && !watcher.isConnected) {
            Log.d(TAG, "WebSocket disconnected — triggering immediate reconnect")
            watcher.reconnectNow()
        } else if (watcher == null) {
            Log.d(TAG, "RoomWatcher not running — requesting start via WatchdogService")
            val intent = Intent(this, WatchdogService::class.java).apply {
                action = WatchdogService.ACTION_START_ROOM_WATCHER
            }
            try {
                startForegroundService(intent)
            } catch (e: RuntimeException) {
                // FCM の優先度が下げられると断られる。着信の表示は続ける
                Log.w(TAG, "WatchdogService not started", e)
            }
        }

        if (data["type"] == "app_update") {
            handleAppUpdate(data)
            return
        }

        if (data["type"] == "test") {
            Log.w(TAG, "Showing test notification as incoming call")
            IncomingCalls.showTest(this, deliveryId)
            return
        }

        if (data["type"] == "test_dismiss") {
            Log.w(TAG, "FCM test_dismiss received — dismissing test call")
            IncomingCalls.end(this, IncomingCalls.TEST_ROOM_ID, CallEnd.ANSWERED_ELSEWHERE)
            return
        }

        if (data["type"] != "incoming_call") return

        val roomIdsJson = data["room_ids"] ?: return
        val timestamp = data["timestamp"]?.toLongOrNull() ?: 0

        // 鮮度チェック: 60秒以上前のメッセージはスキップ
        if (System.currentTimeMillis() - timestamp > 60_000) {
            Log.d(TAG, "Skipping stale FCM notification (age=${System.currentTimeMillis() - timestamp}ms)")
            return
        }

        // room_ids を解析
        val roomIds = try {
            val arr = JSONArray(roomIdsJson)
            (0 until arr.length()).map { arr.getString(it) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse room_ids", e)
            return
        }

        if (roomIds.isEmpty()) return

        // 重複排除: WebSocket で既に通知済みの room はスキップ
        val currentWatcher = RoomWatcher.activeInstance
        val newRoomIds = if (currentWatcher?.isConnected == true) {
            roomIds.filter { !currentWatcher.hasNotifiedRoom(it) }
        } else {
            roomIds
        }

        if (newRoomIds.isEmpty()) {
            // 上で付けた後に WebSocket が鳴らしたかもしれない
            delivery?.let { IncomingCalls.attachDelivery(this, it) }
            Log.d(TAG, "All rooms already notified via WebSocket — skipping FCM")
            return
        }

        // 最初の新規 room で着信画面を表示
        val roomId = newRoomIds.firstOrNull { IncomingCalls.isNew(this, it, fromList = false) }
        if (roomId == null) {
            delivery?.let { IncomingCalls.attachDelivery(this, it) }
            return
        }
        Log.d(TAG, "Showing incoming call for room: $roomId (via FCM)")

        IncomingCalls.showTenko(this, roomId, fromList = false, delivery)
    }

    private fun handleSettingsChanged() {
        // WebViewActivity が生きていれば fetchDeviceSettingsAndAutoStart に委譲
        // (RoomWatcher停止 + WatchdogService停止 + 状態報告 すべて処理される)
        val activity = com.example.alcoholchecker.ui.webview.WebViewActivity.activeInstance
        if (activity != null) {
            Log.d(TAG, "settings_changed: delegating to WebViewActivity")
            activity.runOnUiThread {
                com.example.alcoholchecker.ui.webview.WebViewActivity.refreshSettingsFromFcm()
            }
            return
        }

        // WebViewActivity が無い場合 (バックグラウンド) はここで処理
        CoroutineScope(Dispatchers.IO).launch {
            val prefs = getSharedPreferences("device_settings", MODE_PRIVATE)
            val deviceId = prefs.getString("device_id", null)
            if (deviceId.isNullOrEmpty()) return@launch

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
                        DeviceToken.get(this@MyFirebaseMessagingService)
                            ?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
                        try {
                            if (conn.responseCode != 200) return@launch
                            conn.inputStream.bufferedReader().readText()
                        } finally {
                            conn.disconnect()
                        }
                    }

                val settings = DeviceSettings.save(this@MyFirebaseMessagingService, response)
                val alwaysOn = settings.alwaysOn
                val status = settings.status

                val shouldRun = status == "active" && alwaysOn
                if (!shouldRun) {
                    Log.d(TAG, "settings_changed: always_on=$alwaysOn status=$status — stopping WatchdogService")
                    val intent = Intent(this@MyFirebaseMessagingService, WatchdogService::class.java)
                    stopService(intent)
                }

                reportWatchdogState(deviceId, shouldRun)
            } catch (e: Exception) {
                Log.e(TAG, "handleSettingsChanged failed", e)
            }
        }
    }

    private fun reportWatchdogState(deviceId: String, running: Boolean) {
        try {
            val url = java.net.URL("${apiBase()}/api/devices/report-watchdog")
            val conn = url.openConnection() as java.net.HttpURLConnection
            conn.requestMethod = "PUT"
            conn.setRequestProperty("Content-Type", "application/json")
            // device JWT (lockdown 対応、Refs rust-alc-api#434 caller #5)。無ければ付けない。
            DeviceToken.get(this@MyFirebaseMessagingService)
                ?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.doOutput = true
            val body = """{"device_id":"$deviceId","running":$running}"""
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            Log.d(TAG, "reportWatchdogState: running=$running HTTP $code")
            conn.disconnect()
        } catch (e: Exception) {
            Log.e(TAG, "reportWatchdogState failed", e)
        }
    }

    private fun handleAppUpdate(data: Map<String, String>) {
        val targetVersionCode = data["version_code"]?.toIntOrNull() ?: 0
        val targetVersionName = data["version_name"] ?: ""
        // PR dev build 配信用: 指定があれば releases/latest 以外 (dev prerelease asset) から DL。
        // 自 repo の GitHub Releases asset のみ許可 (それ以外は無視して releases/latest fallback)
        val downloadUrl = data["download_url"]?.takeIf { url ->
            runCatching {
                val u = java.net.URI(url)
                u.scheme == "https" && u.host == "github.com" &&
                    u.path?.startsWith("/ippoan/AlcoholChecker/releases/download/") == true
            }.getOrDefault(false)
        }

        // バージョンチェック
        val currentVersionCode = try {
            val info = packageManager.getPackageInfo(packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                info.versionCode
            }
        } catch (e: Exception) { 0 }

        if (targetVersionCode > 0 && currentVersionCode >= targetVersionCode) {
            Log.d(TAG, "app_update: already at version $currentVersionCode, skipping")
            return
        }

        Log.d(TAG, "app_update: starting OTA update (target v$targetVersionName/$targetVersionCode, url=${downloadUrl ?: "default"})")
        val intent = Intent(this, OtaUpdateService::class.java).apply {
            putExtra("version_code", targetVersionCode)
            putExtra("version_name", targetVersionName)
            if (!downloadUrl.isNullOrEmpty()) {
                putExtra("download_url", downloadUrl)
            }
        }
        startForegroundService(intent)
    }

    private fun registerTokenWithBackend(deviceId: String, token: String) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val url = java.net.URL("${apiBase()}/api/devices/register-fcm-token")
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "PUT"
                conn.setRequestProperty("Content-Type", "application/json")
                // device JWT (lockdown 対応、Refs rust-alc-api#434 caller #5)。無ければ付けない。
                DeviceToken.get(this@MyFirebaseMessagingService)
                    ?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.doOutput = true

                val body = """{"device_id":"$deviceId","fcm_token":"$token"}"""
                conn.outputStream.use { it.write(body.toByteArray()) }

                val code = conn.responseCode
                Log.d(TAG, "FCM token registration: HTTP $code")
                conn.disconnect()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to register FCM token", e)
            }
        }
    }

    /** Register FCM token from outside the service (e.g. on app startup) */
    object TokenRegistrar {
        fun register(context: Context, deviceId: String, token: String) {
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val url = java.net.URL("${EnvironmentStore.apiBase(context)}/api/devices/register-fcm-token")
                    val conn = url.openConnection() as java.net.HttpURLConnection
                    conn.requestMethod = "PUT"
                    conn.setRequestProperty("Content-Type", "application/json")
                    // device JWT (lockdown 対応、Refs rust-alc-api#434 caller #5)。無ければ付けない。
                    DeviceToken.get(context)
                        ?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
                    conn.connectTimeout = 5000
                    conn.readTimeout = 5000
                    conn.doOutput = true

                    val body = """{"device_id":"$deviceId","fcm_token":"$token"}"""
                    conn.outputStream.use { it.write(body.toByteArray()) }

                    val code = conn.responseCode
                    Log.w("FCMTokenRegistrar", "FCM token registration: HTTP $code")
                    conn.disconnect()
                    if (code in 200..299) {
                        context.getSharedPreferences("device_settings", MODE_PRIVATE)
                            .edit()
                            .putString("fcm_token", token)
                            .putString("fcm_token_registered", token)
                            .apply()
                        Log.w("FCMTokenRegistrar", "FCM token saved to backend successfully")
                    } else {
                        Log.w("FCMTokenRegistrar", "FCM token registration failed: HTTP $code")
                    }
                } catch (e: Exception) {
                    Log.e("FCMTokenRegistrar", "Failed to register FCM token", e)
                }
            }
        }
    }
}
