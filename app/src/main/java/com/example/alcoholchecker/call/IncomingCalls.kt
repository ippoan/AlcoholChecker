package com.example.alcoholchecker.call

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.lifecycle.Lifecycle
import com.example.alcoholchecker.alarm.SeatAlarm
import com.example.alcoholchecker.alarm.SeatAlarmPermissions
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

    fun showTenko(ctx: Context, roomId: String) = show(ctx, roomId, "ドライバー点呼要求", isTest = false)

    fun showTest(ctx: Context) = show(ctx, TEST_ROOM_ID, "FCMテスト通知", isTest = true)

    private fun show(ctx: Context, roomId: String, callerName: String, isTest: Boolean) {
        val app = ctx.applicationContext
        synchronized(this) {
            // WebSocket と FCM の両方から届く
            if (!isNew(app, roomId)) return
            val now = System.currentTimeMillis()
            load(app).values.filter { CallPolicy.isNew(it, now) }.forEach { remove(app, it.roomId) }
            val call = IncomingCall(roomId, callerName, isTest, now + CallPolicy.RING_MS)
            save(app, call)
            IncomingCallNotifications.scheduleTimeout(app, call)
            present(app, call)
        }
        SeatAlarmPermissions.remind(app)
    }

    /** 鳴っている・終わったばかりの着信でないか */
    fun isNew(ctx: Context, roomId: String): Boolean =
        CallPolicy.isNew(load(ctx)[roomId], System.currentTimeMillis())

    /** 部屋が無くなった。同じ部屋からのかけ直しを、新しい着信として鳴らす */
    fun forgetEnded(ctx: Context, roomId: String) = synchronized(this) {
        if (load(ctx)[roomId]?.endedAt != null) remove(ctx, roomId)
    }

    private fun present(ctx: Context, call: IncomingCall) {
        val visible = isAppVisible()
        val how = CallPolicy.presentation(SeatAlarm.isRinging(ctx), visible || canOpenFromBackground(ctx))
        Log.i(TAG, "show as $how")
        IncomingCallNotifications.show(ctx, call, how)
        if (how != CallPresentation.DIRECT) return
        try {
            ctx.startActivity(IncomingCallActivity.intent(ctx, call.roomId, ring = true))
        } catch (e: RuntimeException) {
            Log.w(TAG, "call screen not opened", e)
        }
        if (visible) return
        // 裏からの起動は、断られても例外にならない。画面が出ていなければ全画面の通知に切り替える
        main.postDelayed({
            synchronized(this) {
                if (find(ctx, call.roomId) != null && !IncomingCallActivity.isOpen(call.roomId) &&
                    !SeatAlarm.isRinging(ctx)
                ) {
                    Log.w(TAG, "call screen blocked, using full screen notification")
                    IncomingCallNotifications.show(ctx, call, CallPresentation.FULL_SCREEN)
                }
            }
        }, OPEN_CHECK_MS)
    }

    private fun isAppVisible(): Boolean = IncomingCallActivity.visible ||
        WebViewActivity.activeInstance?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true

    /** 点呼のキオスク (Device Owner) などでは、裏からでも画面を直接開けている。その動きは変えない */
    private fun canOpenFromBackground(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Settings.canDrawOverlays(ctx) ||
            ctx.getSystemService(DevicePolicyManager::class.java)?.isDeviceOwnerApp(ctx.packageName) == true

    /** 止める (出た・拒否した・ほかの端末が出た・取り消された)。不在は残さない */
    fun dismiss(ctx: Context, roomId: String) {
        val app = ctx.applicationContext
        synchronized(this) {
            load(app)[roomId]?.let {
                if (it.isTest) remove(app, roomId) else save(app, it.copy(endedAt = System.currentTimeMillis()))
            }
            IncomingCallNotifications.cancel(app, roomId)
        }
        main.post { IncomingCallActivity.close(roomId) }
    }

    /** 鳴り終わった */
    internal fun timeout(ctx: Context, roomId: String) {
        val app = ctx.applicationContext
        val call = synchronized(this) { load(app)[roomId] }?.takeIf { it.endedAt == null } ?: return
        Log.i(TAG, "missed")
        dismiss(app, roomId)
        IncomingCallNotifications.showMissed(app, call)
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
                if (o.has("ended_at")) o.getLong("ended_at") else null,
            )
        } catch (e: JSONException) {
            Log.e(TAG, "call unreadable", e)
            null
        }
    }.associateBy { it.roomId }

    private fun save(ctx: Context, call: IncomingCall) {
        val value = JSONObject().put("caller", call.callerName).put("test", call.isTest).put("until", call.until)
            .put("ended_at", call.endedAt)
        prefs(ctx).edit().putString(call.roomId, value.toString()).apply()
    }

    private fun remove(ctx: Context, roomId: String) = prefs(ctx).edit().remove(roomId).apply()
}
