package com.example.alcoholchecker.call

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.Lifecycle
import com.example.alcoholchecker.alarm.SeatAlarm
import com.example.alcoholchecker.alarm.SeatAlarmPermissions
import com.example.alcoholchecker.alarm.SeatAlarmReceipts
import com.example.alcoholchecker.service.canOpenFromBackground
import com.example.alcoholchecker.ui.webview.WebViewActivity
import org.json.JSONException
import org.json.JSONObject

/**
 * 点呼の着信の入口。表示・停止・不在をここにまとめる。
 *
 * 着信は SharedPreferences に持つ。画面が出ていなくても、プロセスが入れ替わっても、
 * 通知と音を止められるようにするため。
 */
object IncomingCalls {
    const val TEST_ROOM_ID = "fcm-test"

    private const val TAG = "IncomingCalls"
    private const val OPEN_CHECK_MS = 2_000L

    private val main = Handler(Looper.getMainLooper())

    /** @param fromList 部屋の一覧 (WebSocket) に現れた。false なら FCM */
    fun showTenko(ctx: Context, roomId: String, fromList: Boolean, delivery: CallDelivery? = null) =
        show(ctx, roomId, isTest = false, fromList, delivery?.takeIf { it.roomId == roomId })

    fun showTest(ctx: Context, deliveryId: String?) =
        show(ctx, TEST_ROOM_ID, isTest = true, fromList = false, deliveryId?.let { CallDelivery(it, TEST_ROOM_ID) })

    private fun show(
        ctx: Context, roomId: String, isTest: Boolean, fromList: Boolean, delivery: CallDelivery?,
    ) {
        val app = ctx.applicationContext
        synchronized(this) {
            // WebSocket と FCM の両方から届く
            if (!isNew(app, roomId, fromList)) {
                if (delivery != null) attachDelivery(app, delivery)
                // FCM が一覧より先に鳴らしていても、一覧から消えたら切れたと分かるようにする
                if (fromList) load(app)[roomId]?.takeIf { !it.seen }?.let { save(app, it.copy(seen = true)) }
                return
            }
            val now = System.currentTimeMillis()
            load(app).values.filter { CallPolicy.isNew(it, now, fromList = false) }.forEach { remove(app, it.roomId) }
            val call = IncomingCall(
                roomId, delivery?.caller ?: CallKind.of(roomId).detail, isTest, now + CallPolicy.RING_MS,
                seen = fromList, deliveryId = delivery?.id,
            )
            IncomingCallNotifications.scheduleTimeout(app, call)
            present(app, call)
        }
        SeatAlarmPermissions.remind(app)
    }

    /**
     * WebSocket で先に鳴った着信に、後から届いた FCM の記録の id と氏名を付ける。もう終わっていれば結果をすぐ知らせる。
     * 鳴っていれば画面と通知の文だけを替え、鳴らし直さない。
     * これから新しく鳴らす部屋なら何もしない ([showTenko] に渡す)
     */
    fun attachDelivery(ctx: Context, delivery: CallDelivery) {
        val app = ctx.applicationContext
        val call = synchronized(this) {
            val known = load(app)[delivery.roomId] ?: return
            val now = System.currentTimeMillis()
            if (CallPolicy.isNew(known, now, fromList = false)) return
            val attached = known.withDelivery(delivery)
            if (attached == known) return
            save(app, attached)
            if (attached.callerName != known.callerName && attached.isRinging(now)) {
                IncomingCallNotifications.updateText(app, attached)
                main.post { IncomingCallActivity.showCaller(attached.roomId, attached.callerName) }
            }
            // 結果は id が付いたときに知らせてある
            if (attached.deliveryId == known.deliveryId) return
            attached
        }
        reportResult(app, call)
    }

    /** 終わっていて、記録の id が在れば、最初の終わり方を知らせる */
    private fun reportResult(ctx: Context, call: IncomingCall) {
        val result = call.result ?: return
        val elapsedAt = SystemClock.elapsedRealtime() - (System.currentTimeMillis() - call.resultAt)
        SeatAlarmReceipts.report(ctx, call.deliveryId, result.event, null, elapsedAt)
    }

    /** 鳴っている・終わったばかりの着信でないか */
    fun isNew(ctx: Context, roomId: String, fromList: Boolean): Boolean {
        val known = load(ctx)[roomId]
        val now = System.currentTimeMillis()
        if (CallPolicy.isNew(known, now, fromList)) return true
        val why = when {
            known == null || known.isRinging(now) -> "already ringing"
            known.end == null -> "expired ${(now - known.until) / 1000}s ago without an end"
            else -> "${known.end} ${(now - known.endedAt) / 1000}s ago"
        }
        Log.i(TAG, "not shown: $why (fromList=$fromList)")
        return false
    }

    fun isRinging(ctx: Context): Boolean =
        System.currentTimeMillis().let { now -> load(ctx).values.any { it.isRinging(now) } }

    /** 今ある部屋の一覧が届いた。前に一覧で見た部屋が無ければ、相手が切った */
    fun onRooms(ctx: Context, rooms: Set<String>) {
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        val hungUp = synchronized(this) {
            load(app).values.mapNotNull { before ->
                val after = CallPolicy.afterList(before, rooms, now)
                if (after != before) save(app, after)
                after.takeIf { before.end == null && it.end != null }
            }
        }
        hungUp.forEach {
            Log.i(TAG, "caller hung up")
            IncomingCallNotifications.cancel(app, it.roomId)
            main.post { IncomingCallActivity.close(it.roomId) }
            IncomingCallNotifications.showMissed(app, it)
            reportResult(app, it)
        }
    }

    private fun present(ctx: Context, call: IncomingCall) {
        val visible = isAppVisible()
        val how = CallPolicy.presentation(SeatAlarm.isRinging(ctx), visible || canOpenFromBackground(ctx))
        Log.i(TAG, "show as $how")
        save(ctx, call.copy(screenRings = how == CallPresentation.DIRECT))
        IncomingCallNotifications.show(ctx, call, how)
        if (how != CallPresentation.DIRECT) return
        try {
            ctx.startActivity(IncomingCallActivity.intent(ctx, call.roomId))
        } catch (e: RuntimeException) {
            Log.w(TAG, "call screen not opened", e)
        }
        if (visible) return
        // 裏からの起動は、断られても例外にならない。画面が出ていなければ全画面の通知に切り替える
        main.postDelayed({
            synchronized(this) {
                val current = find(ctx, call.roomId)
                if (current?.screenRings == true && !IncomingCallActivity.isOpen(call.roomId)) {
                    Log.w(TAG, "call screen blocked, using full screen notification")
                    // この後で画面が遅れて開いても、画面は鳴らさない
                    save(ctx, current.copy(screenRings = false))
                    IncomingCallNotifications.show(ctx, current, CallPresentation.FULL_SCREEN)
                }
            }
        }, OPEN_CHECK_MS)
    }

    private fun isAppVisible(): Boolean = IncomingCallActivity.visible ||
        WebViewActivity.activeInstance?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true

    /**
     * 止める。[reason] が不在のときだけ、不在の通知を残す。
     * @param closeScreen false なら着信の画面は残す (ロックの解除を待っている間)
     */
    fun end(ctx: Context, roomId: String, reason: CallEnd, closeScreen: Boolean = true) {
        val app = ctx.applicationContext
        val call = synchronized(this) {
            val call = load(app)[roomId]?.takeIf { it.end == null }?.ended(reason, System.currentTimeMillis())
            when {
                call == null -> Unit
                call.isTest -> remove(app, roomId)
                else -> save(app, call)
            }
            IncomingCallNotifications.cancel(app, roomId)
            call
        }
        if (closeScreen) main.post { IncomingCallActivity.close(roomId) }
        if (call == null) return
        if (reason == CallEnd.MISSED) IncomingCallNotifications.showMissed(app, call)
        reportResult(app, call)
    }

    /** 席の警報が始まった・止まった。警報の間は着信の音を止め、終わってもまだ着信中なら鳴らし直す */
    fun onSeatAlarmChanged(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(this) {
            val calls = load(app).values.filter { it.isRinging(System.currentTimeMillis()) }
            if (calls.isEmpty()) return
            if (SeatAlarm.isRinging(app)) main.post { IncomingCallActivity.silence() }
            calls.forEach { present(app, it) }
        }
    }

    /** 鳴っている着信。無い・鳴り終わったなら null */
    internal fun find(ctx: Context, roomId: String): IncomingCall? =
        load(ctx)[roomId]?.takeIf { it.isRinging(System.currentTimeMillis()) }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("incoming_calls", Context.MODE_PRIVATE)

    private fun load(ctx: Context): Map<String, IncomingCall> = prefs(ctx).all.mapNotNull { (roomId, value) ->
        try {
            val o = JSONObject(value as String)
            IncomingCall(
                roomId, o.getString("caller"), o.getBoolean("test"), o.getLong("until"),
                seen = o.optBoolean("seen"),
                screenRings = o.optBoolean("screen_rings"),
                end = CallEnd.entries.find { it.name == o.optString("end") },
                endedAt = o.optLong("ended_at"),
                result = CallEnd.entries.find { it.name == o.optString("result") },
                resultAt = o.optLong("result_at"),
                deliveryId = if (o.has("delivery_id")) o.getString("delivery_id") else null,
            )
        } catch (e: JSONException) {
            Log.e(TAG, "call unreadable", e)
            null
        }
    }.associateBy { it.roomId }

    private fun save(ctx: Context, call: IncomingCall) {
        val value = JSONObject().put("caller", call.callerName).put("test", call.isTest).put("until", call.until)
            .put("seen", call.seen).put("screen_rings", call.screenRings)
            .put("end", call.end?.name).put("ended_at", call.endedAt)
            .put("result", call.result?.name).put("result_at", call.resultAt).put("delivery_id", call.deliveryId)
        prefs(ctx).edit().putString(call.roomId, value.toString()).apply()
    }

    private fun remove(ctx: Context, roomId: String) = prefs(ctx).edit().remove(roomId).apply()
}
