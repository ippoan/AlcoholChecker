package com.example.alcoholchecker.service

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Build
import android.provider.Settings

/** 画面が応答しないときに、プロセスを落として起き直すか。Android に依らない判定 */
object WatchdogPolicy {
    private const val HEARTBEAT_TIMEOUT_MS = 60_000L

    fun isSilent(elapsedMs: Long): Boolean = elapsedMs > HEARTBEAT_TIMEOUT_MS

    /**
     * @param hasScreen 見張る画面が在る
     * @param canReopen 起き直した後、裏から画面を開ける端末か ([canOpenFromBackground])
     * @param ringing 席の警報か着信が鳴っている
     */
    fun shouldKill(elapsedMs: Long, hasScreen: Boolean, canReopen: Boolean, ringing: Boolean): Boolean =
        // 画面が無く、開き直せもしないなら、落としても直るものが無い
        isSilent(elapsedMs) && (hasScreen || canReopen) && !ringing
}

/** 裏から画面を直接開ける端末か。点呼のキオスク (Device Owner) など */
fun canOpenFromBackground(ctx: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Settings.canDrawOverlays(ctx) ||
        ctx.getSystemService(DevicePolicyManager::class.java)?.isDeviceOwnerApp(ctx.packageName) == true
