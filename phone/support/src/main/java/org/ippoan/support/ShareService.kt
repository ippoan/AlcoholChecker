package org.ippoan.support

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Point
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.view.WindowManager
import org.json.JSONArray
import org.json.JSONObject

/** 共有している間だけ動く。通知の「共有をやめる」で、本人がいつでも止められる。 */
class ShareService : Service(), ShareSession.Listener {
    companion object {
        private const val CHANNEL = "share"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "stop"
        private const val EXTRA_PERMISSION = "permission"

        private var current: ShareService? = null
        val isSharing get() = current != null
        val isWatched get() = current?.watched == true

        /** 最後に終わった理由など、画面に出す文 */
        var notice: String? = null

        /** 出ている画面の描き直し */
        var onChange: (() -> Unit)? = null

        /** [permission] は、本人が画面の共有を許可した結果 */
        fun start(context: Context, permission: Intent) {
            notice = null
            context.startForegroundService(
                Intent(context, ShareService::class.java).putExtra(EXTRA_PERMISSION, permission)
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ShareService::class.java))
        }

        /** ユーザー補助がオン・オフになった */
        fun inputChanged() {
            current?.session?.sendPhoneInfo()
            onChange?.invoke()
        }
    }

    private var session: ShareSession? = null
    private var watched = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val permission = intent?.let {
            @Suppress("DEPRECATION") it.getParcelableExtra<Intent>(EXTRA_PERMISSION)
        }
        if (permission == null || session != null) {
            if (intent?.action == ACTION_STOP || session == null) stopSelf()
            return START_NOT_STICKY
        }
        // Android 14 は、画面を取り始める前に mediaProjection の種類で前に出ていることを求める
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification())
        }
        current = this
        val size = screen()
        session = ShareSession(this, permission, this).apply { start(size.x, size.y) }
        RemoteInputService.instance?.showBadge()
        onChange?.invoke()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        session?.close()
        session = null
        if (current === this) current = null
        RemoteInputService.instance?.hideBadge()
        onChange?.invoke()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val size = screen()
        session?.resize(size.x, size.y)
    }

    private fun screen(): Point = Point().also {
        @Suppress("DEPRECATION")
        getSystemService(WindowManager::class.java).defaultDisplay.getRealSize(it)
    }

    override fun onViewer(connected: Boolean) {
        watched = connected
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
        onChange?.invoke()
    }

    override fun onCommand(command: RemoteCommand) {
        if (command is RemoteCommand.Button && command.id == "end") return onEnd("管理者が共有を終了しました")
        RemoteInputService.instance?.perform(command)
    }

    override fun onEnd(reason: String?) {
        notice = reason
        stopSelf()
    }

    override fun phoneInfo(): JSONObject {
        val canControl = RemoteInputService.instance != null
        fun button(id: String, label: String, group: String) =
            JSONObject().put("id", id).put("label", label).put("group", group)
        val buttons = JSONArray()
        if (canControl) {
            buttons.put(button("back", "戻る", "nav")).put(button("home", "ホーム", "nav"))
                .put(button("recents", "履歴", "nav")).put(button("notifications", "通知", "nav"))
                .put(button("look_left", "← 左を見る", "nav")).put(button("look_right", "右を見る →", "nav"))
                .put(button("camera", "カメラを開く", "camera"))
        }
        buttons.put(button("end", "共有を終わる", "end"))
        val network = getSystemService(ConnectivityManager::class.java)
        val wifi = network.getNetworkCapabilities(network.activeNetwork)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        return JSONObject()
            .put("model", Build.MODEL)
            .put("buttons", buttons)
            .put("hint", if (canControl) "" else "見るだけです。操作するには、携帯のユーザー補助で「${applicationInfo.loadLabel(packageManager)}」をオンにしてもらってください")
            .put("ssid", "")
            .put("wifiConnected", wifi)
            .put("phoneNumber", "")
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "画面の共有", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, SupportActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, ShareService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_share)
            .setContentTitle(if (watched) "管理者がこの画面を見ています" else "画面を共有しています (管理者を待っています)")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop_share), stop).build())
            .build()
    }
}
