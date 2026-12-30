package com.example.alcoholchecker.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/** 通知の「止める」、鳴り直しの予約、鳴っている間の再起動と更新を受ける。 */
class SeatAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.i(TAG, "receiver ${intent.action}")
        when (intent.action) {
            ACTION_STOP -> SeatAlarm.dismiss(context)
            ACTION_TIMER -> SeatAlarm.resume(context)
            // 再起動の知らせから直接始めたサービスの音は、OS に消されることがある (Android 17)。予約を挟む
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED ->
                if (SeatAlarm.isRinging(context)) SeatAlarmTimer.set(context, 5_000)
        }
    }

    companion object {
        private const val ACTION_STOP = "com.example.alcoholchecker.SEAT_ALARM_STOP"
        private const val ACTION_TIMER = "com.example.alcoholchecker.SEAT_ALARM_TIMER"

        private fun pending(ctx: Context, action: String) = PendingIntent.getBroadcast(
            ctx, 0,
            Intent(ctx, SeatAlarmReceiver::class.java).setAction(action).addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
            PendingIntent.FLAG_IMMUTABLE,
        )

        internal fun stopIntent(ctx: Context) = pending(ctx, ACTION_STOP)
        internal fun timerIntent(ctx: Context) = pending(ctx, ACTION_TIMER)
    }
}

/** 鳴り直しの予約。常に 1 件だけで、入れ直すと上書きになる。 */
internal object SeatAlarmTimer {
    fun set(ctx: Context, delayMs: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val at = System.currentTimeMillis() + delayMs
        val pi = SeatAlarmReceiver.timerIntent(ctx)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
            // 目覚まし扱いは Doze の回数制限を受けず、裏から foreground service を始められる
            am.setAlarmClock(AlarmManager.AlarmClockInfo(at, null), pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    fun cancel(ctx: Context) =
        ctx.getSystemService(AlarmManager::class.java).cancel(SeatAlarmReceiver.timerIntent(ctx))
}
