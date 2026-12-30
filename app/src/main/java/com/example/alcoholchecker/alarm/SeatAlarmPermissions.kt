package com.example.alcoholchecker.alarm

import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/** 席の警報に要る許可のうち、足りないもの */
class MissingPermission(val message: String, val settings: Intent)

object SeatAlarmPermissions {
    /** 足りない許可を 1 つ返す。点呼のキオスク (Device Owner) には求めない */
    fun missing(ctx: Context): MissingPermission? {
        if (ctx.getSystemService(DevicePolicyManager::class.java)?.isDeviceOwnerApp(ctx.packageName) == true) return null
        if (!SeatAlarmNotifications.enabled(ctx)) {
            return MissingPermission(
                "通知が切れているため、席の警報の画面が出ません",
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName),
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            !ctx.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()
        ) {
            return MissingPermission(
                "全画面の表示が許可されていないため、ロック中に席の警報の画面が出ません",
                Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:${ctx.packageName}")),
            )
        }
        return null
    }

    /** アプリの画面に出す案内。「閉じる」を押した後は、次に警報が届くまで出さない */
    fun hint(ctx: Context): MissingPermission? =
        if (SeatAlarmStore(ctx).hintDismissed) null else missing(ctx)

    fun dismissHint(ctx: Context) {
        SeatAlarmStore(ctx).hintDismissed = true
    }
}
