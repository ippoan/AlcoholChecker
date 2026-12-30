package com.example.alcoholchecker.alarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.media.AudioAttributes
import android.net.Uri
import com.example.alcoholchecker.R

internal object SeatAlarmNotifications {
    const val ID_SERVICE = 2003
    private const val ID_SCREEN = 2004

    private const val CH_SERVICE = "seat_alarm_service"
    private const val CH_SCREEN = "seat_alarm"
    private const val CH_SOUND = "seat_alarm_sound"

    private var hasSound = false

    private fun nm(ctx: Context) = ctx.getSystemService(NotificationManager::class.java)

    fun ensureChannels(ctx: Context) {
        val alarm = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
        // 番号 (R.raw) はビルドで変わり、チャンネルの音は後から替えられないので、名前で指す
        val sound = Uri.parse("android.resource://${ctx.packageName}/raw/seat_alarm")
        nm(ctx).createNotificationChannels(
            listOf(
                NotificationChannel(CH_SCREEN, "席の警報", NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(null, null)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                },
                NotificationChannel(CH_SOUND, "席の警報 (予備)", NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(sound, alarm)
                    enableVibration(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                },
                NotificationChannel(CH_SERVICE, "席の警報を鳴らしている表示", NotificationManager.IMPORTANCE_LOW)
                    .apply { setShowBadge(false) },
            ),
        )
    }

    /** 利用者が警報の通知を切っていないか */
    fun enabled(ctx: Context): Boolean =
        nm(ctx).areNotificationsEnabled() && listOf(CH_SCREEN, CH_SOUND).all {
            val channel = nm(ctx).getNotificationChannel(it)
            channel == null || channel.importance >= NotificationManager.IMPORTANCE_HIGH
        }

    private fun builder(ctx: Context, channel: String): Notification.Builder {
        val state = SeatAlarmStore(ctx).state
        val text = state.describe()
        val screen = PendingIntent.getActivity(ctx, 0, SeatAlarmActivity.intent(ctx), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_seat_alarm)
            .setContentTitle(SeatAlarm.title(state))
            .setContentText(text.replace("\n", " "))
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(screen)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "止める", SeatAlarmReceiver.stopIntent(ctx)).build())
    }

    fun service(ctx: Context): Notification = builder(ctx, CH_SERVICE).build()

    /** 全画面の通知を出し直す。音の代わりをしている間は、通知そのものが鳴り続ける */
    @Synchronized
    fun showScreen(ctx: Context) {
        val screen = PendingIntent.getActivity(ctx, 0, SeatAlarmActivity.intent(ctx), PendingIntent.FLAG_IMMUTABLE)
        val n = builder(ctx, if (hasSound) CH_SOUND else CH_SCREEN).setFullScreenIntent(screen, true).build()
        if (hasSound) n.flags = n.flags or Notification.FLAG_INSISTENT
        nm(ctx).cancel(ID_SCREEN) // 更新では全画面が開き直さない
        nm(ctx).notify(ID_SCREEN, n)
    }

    /** サービスで音を出せないとき、鳴り続ける通知に切り替える */
    @Synchronized
    fun setSoundFallback(ctx: Context, on: Boolean) {
        if (on == hasSound) return
        hasSound = on
        showScreen(ctx)
    }

    @Synchronized
    fun cancelScreen(ctx: Context) {
        hasSound = false
        nm(ctx).cancel(ID_SCREEN)
    }
}
