package org.ippoan.employee

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * 新しい版があるかを調べ、あれば APK をブラウザで開く。入れる操作は OS とブラウザに任せるので、
 * 「ほかのアプリを入れる」許可は要らない。
 *
 * Play から入れた携帯 (会社の管理ツール) では何もしない。更新は Play がし、Play で配ったアプリが自分で更新するのは
 * 規約で禁じられている。
 */
object Update {
    private const val TAG = "Update"
    private const val RELEASES = "https://github.com/ippoan/AlcoholChecker/releases/download"
    private const val PLAY_STORE = "com.android.vending"
    private const val TIMEOUT_MS = 10_000

    /** 新しい版の名前。無い・まだ調べていない・調べられないときは null */
    var available: String? = null
        private set

    /** 版の横に出す、調べた結果。Play から入れた携帯では調べないので null */
    var status: String? = null
        private set

    fun versionName(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

    /** 調べている途中か */
    var checking = false
        private set

    /** この携帯で、アプリが自分で更新を案内するか (Play から入れた物は Play が更新する) */
    fun isUsed(context: Context) = installer(context) != PLAY_STORE

    fun check(context: Context, onDone: () -> Unit) {
        val c = context.applicationContext
        if (!isUsed(c) || checking) return
        checking = true
        onDone()
        thread {
            val found = try {
                Result.success(newer(fetch(), c.packageManager.getPackageInfo(c.packageName, 0).longVersionCode))
            } catch (e: Exception) { // 通信できない・応答の形が違う
                Log.w(TAG, "新しい版を調べられない (${e.javaClass.simpleName})")
                Result.failure(e)
            }
            Handler(Looper.getMainLooper()).post {
                checking = false
                // 調べられなかったときは、前に見つけた分を消さない
                found.onSuccess { available = it }
                status = when {
                    found.isFailure -> "新しい版を調べられませんでした。通信を確かめて、開き直してください"
                    available == null -> "最新です"
                    else -> null
                }
                onDone()
            }
        }
    }

    /** APK を開く。落とし終わると、入れるかを OS が聞く */
    fun open(context: Context) {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(apkUrl(available ?: return))))
    }

    /** 版ごとの置き場の APK。employee-latest の APK は、次の版に差し替えている間 404 になる */
    internal fun apkUrl(version: String) = "$RELEASES/employee-v$version/employee-release.apk"

    /** `{"version_code": 11, "version_name": "0.1.8"}` が、いまの版より新しければその名前 */
    internal fun newer(json: String, current: Long): String? =
        JSONObject(json).run { getString("version_name").takeIf { getLong("version_code") > current } }

    private fun fetch(): String {
        val connection = URL("$RELEASES/employee-latest/version.json").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.useCaches = false
            return connection.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
        } finally {
            connection.disconnect()
        }
    }

    private fun installer(context: Context): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
        } else {
            @Suppress("DEPRECATION") context.packageManager.getInstallerPackageName(context.packageName)
        }
}
