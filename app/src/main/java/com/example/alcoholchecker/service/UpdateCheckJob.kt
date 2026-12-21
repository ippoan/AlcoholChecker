package com.example.alcoholchecker.service

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.pm.PackageInfoCompat
import com.example.alcoholchecker.R
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import kotlin.concurrent.thread

/**
 * 新しい正式版が出ていないかを 1 日 1 回まで確かめ、あれば通知する。
 * 端末登録が無い個人の携帯には FCM の更新の合図が届かないため、PC の呼び出しを合図に動く
 * (ippoan/alc-app#1228)。入れるかどうかは利用者が通知を押して決める。
 */
class UpdateCheckJob : JobService() {

    override fun onStartJob(params: JobParameters): Boolean {
        thread {
            try {
                check()
            } catch (e: Exception) {
                // 確かめた時刻を残さないので、次の呼び出しでやり直す
                Log.w(TAG, "Update check failed", e)
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false

    private fun check() {
        val latest = fetchLatest()
        // 時刻を残すと 24 時間は確かめないので、同じ版の通知も 1 日 1 回までになる
        prefs(this).edit().putLong(KEY_CHECKED_AT, System.currentTimeMillis()).apply()
        val current = PackageInfoCompat.getLongVersionCode(packageManager.getPackageInfo(packageName, 0))
        Log.i(TAG, "current=$current latest=${latest.code} (${latest.name})")
        if (latest.code > current) notifyUpdate(latest.name)
    }

    private fun fetchLatest(): Release {
        val connection = URL(LATEST_URL).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "HEAD"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            val status = connection.responseCode
            val location = connection.getHeaderField("Location")
            return location?.let { parseRelease(it) }
                ?: throw IllegalStateException("unexpected response: HTTP $status location=$location")
        } finally {
            connection.disconnect()
        }
    }

    // 許可が無ければ通知は出ないだけで、例外にはならない
    @SuppressLint("MissingPermission")
    private fun notifyUpdate(versionName: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "新しい版のお知らせ", NotificationManager.IMPORTANCE_DEFAULT)
        )
        val update = PendingIntent.getForegroundService(
            this, 0,
            Intent(this, OtaUpdateService::class.java)
                .putExtra(OtaUpdateService.EXTRA_KEEP_INSTALL_NOTIFICATION, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        nm.notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("アプリの新しい版があります ($versionName)")
                .setContentText("タップすると更新を始めます")
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentIntent(update)
                .setAutoCancel(true)
                .build()
        )
    }

    private class Release(val name: String, val code: Long)

    companion object {
        private const val TAG = "UpdateCheck"
        private const val JOB_ID = 122801
        private const val INTERVAL_MS = 24 * 60 * 60 * 1000L
        private const val PREFS_NAME = "update_check"
        private const val KEY_CHECKED_AT = "checked_at"
        private const val CHANNEL_ID = "update_available"
        private const val NOTIFICATION_ID = 9003
        private const val LATEST_URL = "https://github.com/ippoan/AlcoholChecker/releases/latest"
        private const val TAG_PATH = "/ippoan/AlcoholChecker/releases/tag/"
        private val TAG_FORMAT = Regex("v(\\d+\\.\\d+\\.\\d+)\\+(\\d{1,9})")

        private fun prefs(context: Context): SharedPreferences =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        /** 前に確かめてから 24 時間たっていれば、ネットワークがあるときに 1 回だけ動くジョブを予約する。 */
        fun scheduleIfDue(context: Context) {
            // キオスク端末の配信は管理者が決める
            val dpm = context.getSystemService(DevicePolicyManager::class.java)
            if (dpm?.isDeviceOwnerApp(context.packageName) == true) return
            // 時計が戻されて負になったときは確かめ直す
            val elapsed = System.currentTimeMillis() - prefs(context).getLong(KEY_CHECKED_AT, 0)
            if (elapsed in 0 until INTERVAL_MS) return
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, UpdateCheckJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .build()
            val ok = scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
            Log.i(TAG, "Update check scheduled: $ok")
        }

        /** 転送先が想定した場所の正式版のタグ (v<versionName>+<versionCode>) でなければ null。 */
        private fun parseRelease(location: String): Release? {
            val uri = URI(location)
            if (uri.scheme != "https" || uri.host != "github.com") return null
            val path = uri.path ?: return null
            if (!path.startsWith(TAG_PATH)) return null
            val match = TAG_FORMAT.matchEntire(path.removePrefix(TAG_PATH)) ?: return null
            return Release(match.groupValues[1], match.groupValues[2].toLong())
        }
    }
}
