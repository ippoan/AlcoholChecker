package com.example.alcoholchecker.alarm

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.Lifecycle
import com.example.alcoholchecker.call.IncomingCalls
import com.example.alcoholchecker.ui.webview.WebViewActivity

internal const val TAG = "SeatAlarm"

/**
 * 席の警報の開始・停止 (ippoan/alc-app#1340)。状態は [SeatAlarmStore] にあり、プロセスが落ちても続きから鳴らせる。
 *
 * FCM の受信 (別スレッド) と画面・サービス (メインスレッド) の両方から呼ばれる。
 */
object SeatAlarm {
    private const val RETRY_MS = 5_000L
    private const val FAST_ATTEMPTS = 5
    private const val SLOW_EVERY = 7

    private val main = Handler(Looper.getMainLooper())

    /** 今の顔ぶれで、画面を出そうとした回数 */
    private var shownFor: SeatAlarmState? = null
    private var attempts = 0

    /** FCM の `type=seat_alarm`。欄は cf-alc-recorder・alc-devices-worker との約束 */
    fun onMessage(ctx: Context, data: Map<String, String>, priority: String?) {
        val receivedAt = SystemClock.elapsedRealtime()
        ring(ctx, data)
        // 捨てた古い開始も「届いた」は知らせる
        SeatAlarmReceipts.report(ctx, data["delivery_id"], SeatAlarmReceipts.RECEIVED, priority, receivedAt)
        SeatAlarmReceipts.flush(ctx)
    }

    private fun ring(ctx: Context, data: Map<String, String>) {
        val seatId = data["seat_id"]
        val at = data["at"]?.toLongOrNull()
        val action = data["action"]
        if (seatId.isNullOrEmpty() || at == null) {
            Log.e(TAG, "message without seat_id or at")
            return
        }
        Log.i(TAG, "message action=$action at=$at")
        when (action) {
            "start" -> {
                val label = data["label"]?.takeIf { it.isNotBlank() } ?: "点呼の席"
                val seat = RingingSeat(label, at, System.currentTimeMillis(), data["delivery_id"])
                update(ctx) { it.start(seatId, seat) }
                SeatAlarmPermissions.remind(ctx)
            }
            "stop" -> update(ctx) { it.stop(seatId, at) }
            else -> Log.w(TAG, "unknown action")
        }
    }

    /** この携帯の警報を止める (画面と通知の「止める」) */
    fun dismiss(ctx: Context) {
        Log.i(TAG, "dismissed by user")
        val stoppedAt = SystemClock.elapsedRealtime()
        update(ctx) { it.dismiss() }.ringing.values.forEach {
            SeatAlarmReceipts.report(ctx, it.deliveryId, SeatAlarmReceipts.STOPPED, null, stoppedAt)
        }
    }

    /** @return 変える前の状態 */
    private fun update(ctx: Context, change: (SeatAlarmState) -> SeatAlarmState): SeatAlarmState {
        val (before, after) = synchronized(this) {
            val store = SeatAlarmStore(ctx)
            val before = store.state
            val after = change(before)
            if (after != before) store.state = after
            before to after
        }
        if (after.ringing.isNotEmpty()) resume(ctx) else main.post { quiet(ctx.applicationContext) }
        if (before.ringing.isEmpty() != after.ringing.isEmpty()) IncomingCalls.onSeatAlarmChanged(ctx)
        return before
    }

    fun isRinging(ctx: Context): Boolean = SeatAlarmStore(ctx).state.ringing.isNotEmpty()

    internal fun title(state: SeatAlarmState): String =
        if (state.testOnly) "席の警報のテスト" else "席が止まっています"

    /** 鳴っているはずなら鳴らす。何度呼んでもよい */
    fun resume(ctx: Context) {
        if (!isRinging(ctx)) return
        SeatAlarmNotifications.ensureChannels(ctx)
        // サービスが起動できない・途中で落ちたときに備え、先に次の予約を入れる
        SeatAlarmTimer.set(ctx, RETRY_MS)
        showScreen(ctx)
        try {
            ctx.startForegroundService(Intent(ctx, SeatAlarmService::class.java))
        } catch (e: RuntimeException) {
            // FCM の優先度が下げられると ForegroundServiceStartNotAllowedException になる
            Log.e(TAG, "service not started", e)
            SeatAlarmNotifications.setSoundFallback(ctx, true)
        }
        main.post {
            SeatAlarmActivity.refresh()
            // 通知が切れていると「止める」の入口が無い。アプリを使っている最中なら画面を直接開く
            if (!SeatAlarmNotifications.enabled(ctx)) {
                WebViewActivity.activeInstance
                    ?.takeIf { it.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
                    ?.let { openScreen(it) }
            }
        }
    }

    /** アプリの画面が前に出るたびに呼ぶ。鳴っていれば「止める」画面を開き、いなければ残ったもの (上げたままの音量) を片付ける */
    fun onAppOpened(activity: Activity) {
        if (isRinging(activity)) {
            resume(activity)
            openScreen(activity)
        } else {
            restoreVolume(activity)
        }
        SeatAlarmReceipts.flush(activity)
    }

    /** 前に出ている画面からだけ呼ぶ (裏からは OS に断られる) */
    private fun openScreen(activity: Activity) {
        if (isRinging(activity) && !SeatAlarmActivity.visible) activity.startActivity(SeatAlarmActivity.intent(activity))
    }

    /**
     * 画面が見えるまで、呼ばれるたびに全画面の通知を出し直す ([SeatAlarmService] が数秒おきに呼ぶ)。
     * 裏からの startActivity は OS に断られるので使わない。使用中の端末では画面の上の通知になる。
     */
    @Synchronized
    internal fun showScreen(ctx: Context) {
        val state = SeatAlarmStore(ctx).state
        if (state.ringing.isEmpty()) return
        if (shownFor?.ringing != state.ringing) {
            shownFor = state
            attempts = 0
        }
        val skip = SeatAlarmActivity.visible || (attempts >= FAST_ATTEMPTS && attempts % SLOW_EVERY != 0)
        attempts++
        if (!skip) SeatAlarmNotifications.showScreen(ctx)
    }

    /** 止まった後の片付け。待っている間に次の警報が始まっていたら何もしない */
    private fun quiet(ctx: Context) {
        if (isRinging(ctx)) return
        synchronized(this) { shownFor = null }
        SeatAlarmTimer.cancel(ctx)
        // サービスを止めた後では音量を変えられない (Android 17 以降)
        restoreVolume(ctx)
        SeatAlarmService.stop()
        SeatAlarmActivity.close()
        SeatAlarmNotifications.cancelScreen(ctx)
    }

    internal fun raiseVolume(ctx: Context) {
        val store = SeatAlarmStore(ctx)
        val am = ctx.getSystemService(AudioManager::class.java)
        if (store.savedVolume == null) store.savedVolume = am.getStreamVolume(AudioManager.STREAM_ALARM)
        setVolume(am, am.getStreamMaxVolume(AudioManager.STREAM_ALARM))
    }

    internal fun restoreVolume(ctx: Context) {
        val store = SeatAlarmStore(ctx)
        val volume = store.savedVolume ?: return
        val am = ctx.getSystemService(AudioManager::class.java)
        setVolume(am, volume)
        // OS は黙って無視することがある。戻っていなければ、次にアプリを開いたときにもう一度戻す
        if (am.getStreamVolume(AudioManager.STREAM_ALARM) == volume) store.savedVolume = null
    }

    private fun setVolume(am: AudioManager, volume: Int) {
        try {
            am.setStreamVolume(AudioManager.STREAM_ALARM, volume, 0)
        } catch (e: RuntimeException) {
            Log.w(TAG, "alarm volume not changed", e)
        }
    }
}
