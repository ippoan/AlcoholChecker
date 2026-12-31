package com.example.alcoholchecker.call

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import com.example.alcoholchecker.R
import com.example.alcoholchecker.ui.webview.WebViewActivity

/** 着信の通知。部屋の ID を tag にするので、別のプロセスからでも消せる。 */
internal object IncomingCallNotifications {
    private const val ID_CALL = 2005
    private const val ID_MISSED = 2006

    private const val CH_RING = "incoming_call"
    private const val CH_SILENT = "incoming_call_silent"
    private const val CH_STATUS = "incoming_call_status"

    private const val ACTION_OPEN_MISSED = "com.example.alcoholchecker.OPEN_MISSED_CALL"

    private fun nm(ctx: Context) = ctx.getSystemService(NotificationManager::class.java)

    private fun ensureChannels(ctx: Context) {
        val ring = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build()
        nm(ctx).createNotificationChannels(
            listOf(
                // 音と振動は OS に任せ、マナーモードなど携帯の着信の扱いに従わせる
                NotificationChannel(CH_RING, "点呼の着信", NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE), ring)
                    enableVibration(true)
                    vibrationPattern = IncomingCallActivity.VIBRATION
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                },
                NotificationChannel(CH_SILENT, "点呼の着信 (席の警報中)", NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(null, null)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                },
                NotificationChannel(CH_STATUS, "着信中の表示と不在", NotificationManager.IMPORTANCE_LOW),
            ),
        )
    }

    fun show(ctx: Context, call: IncomingCall, how: CallPresentation) {
        ensureChannels(ctx)
        nm(ctx).cancel(call.roomId, ID_CALL) // 更新では、鳴り直しも全画面の開き直しもしない
        nm(ctx).notify(call.roomId, ID_CALL, build(ctx, call, how))
    }

    /**
     * 出ている通知の文だけを替える。消さずに、チャンネルもフラグも出したときと同じにして、音と全画面に触らない。
     * 出ていなければ何もしない。止めた後に出し直さないよう、[IncomingCalls] のロックの中から呼ぶ
     */
    fun updateText(ctx: Context, call: IncomingCall) {
        val posted = nm(ctx).activeNotifications.find { it.tag == call.roomId && it.id == ID_CALL } ?: return
        val how = when (posted.notification.channelId) {
            CH_RING -> CallPresentation.FULL_SCREEN
            CH_SILENT -> CallPresentation.SILENT
            else -> CallPresentation.DIRECT
        }
        nm(ctx).notify(call.roomId, ID_CALL, build(ctx, call, how))
    }

    private fun build(ctx: Context, call: IncomingCall, how: CallPresentation): Notification {
        val screen = activityIntent(ctx, call.roomId, answer = false)
        val channel = when (how) {
            CallPresentation.FULL_SCREEN -> CH_RING
            CallPresentation.SILENT -> CH_SILENT
            CallPresentation.DIRECT -> CH_STATUS
        }
        val reject = IncomingCallReceiver.pending(ctx, IncomingCallReceiver.ACTION_REJECT, call.roomId)
        val builder = Notification.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_incoming_call)
            .setContentTitle(CallKind.of(call.roomId).title)
            .setContentText(call.callerName)
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setContentIntent(screen)
            .setDeleteIntent(reject)
            // 不在の予約が遅れても鳴り続けない
            .setTimeoutAfter((call.until - System.currentTimeMillis()).coerceAtLeast(0) + 10_000)
            .addAction(Notification.Action.Builder(null, "拒否", reject).build())
            .addAction(Notification.Action.Builder(null, "出る", activityIntent(ctx, call.roomId, answer = true)).build())
        if (how == CallPresentation.FULL_SCREEN) builder.setFullScreenIntent(screen, true)
        val n = builder.build()
        if (how == CallPresentation.FULL_SCREEN) n.flags = n.flags or Notification.FLAG_INSISTENT
        return n
    }

    fun showMissed(ctx: Context, call: IncomingCall) {
        ensureChannels(ctx)
        val open = PendingIntent.getActivity(
            ctx, 0,
            // WatchdogService の通知の PendingIntent (画面を作り直す) と同じものにならないよう、action で分ける
            Intent(ctx, WebViewActivity::class.java).setAction(ACTION_OPEN_MISSED).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        nm(ctx).notify(
            call.roomId, ID_MISSED,
            Notification.Builder(ctx, CH_STATUS)
                .setSmallIcon(R.drawable.ic_incoming_call)
                .setContentTitle(CallKind.of(call.roomId).missedTitle)
                .setContentText(call.callerName)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }

    fun cancel(ctx: Context, roomId: String) {
        nm(ctx).cancel(roomId, ID_CALL)
        ctx.getSystemService(AlarmManager::class.java)
            .cancel(IncomingCallReceiver.pending(ctx, IncomingCallReceiver.ACTION_TIMEOUT, roomId))
    }

    /** プロセスが落ちても鳴り終わるよう、OS に予約する */
    fun scheduleTimeout(ctx: Context, call: IncomingCall) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = IncomingCallReceiver.pending(ctx, IncomingCallReceiver.ACTION_TIMEOUT, call.roomId)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, call.until, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, call.until, pi)
        }
    }

    private fun activityIntent(ctx: Context, roomId: String, answer: Boolean) = PendingIntent.getActivity(
        ctx, if (answer) 1 else 0,
        IncomingCallActivity.intent(ctx, roomId)
            .putExtra(IncomingCallActivity.EXTRA_ANSWER, answer)
            .setData(roomUri(roomId)),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** PendingIntent は extra の違いを見ないので、部屋ごとに分けるために使う */
    fun roomUri(roomId: String): Uri = Uri.fromParts("room", roomId, null)
}

/** 通知の「拒否」(払って消したときも) と、鳴り終わりの予約を受ける。 */
class IncomingCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val roomId = intent.data?.schemeSpecificPart ?: return
        when (intent.action) {
            ACTION_REJECT -> IncomingCalls.end(context, roomId, CallEnd.REJECTED)
            ACTION_TIMEOUT -> IncomingCalls.end(context, roomId, CallEnd.MISSED)
        }
    }

    internal companion object {
        const val ACTION_REJECT = "com.example.alcoholchecker.CALL_REJECT"
        const val ACTION_TIMEOUT = "com.example.alcoholchecker.CALL_TIMEOUT"

        fun pending(ctx: Context, action: String, roomId: String): PendingIntent = PendingIntent.getBroadcast(
            ctx, 0,
            Intent(ctx, IncomingCallReceiver::class.java).setAction(action)
                .setData(IncomingCallNotifications.roomUri(roomId)).addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
            PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
