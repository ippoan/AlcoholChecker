package org.ippoan.employee

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlin.concurrent.thread

/**
 * 1 日 1 回、連絡先の控えを新しくする。着信の名前は画面を開かなくても使うので、番号の変更をここで取り込む。
 * 登録が取り消されていれば [Contacts.sync] が控えを消す。
 */
class ContactsSyncJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        thread {
            // 失敗しても、次の日にまた来る (続けて試して電池を使わない)
            runCatching { Contacts.sync(applicationContext) }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters) = false

    companion object {
        private const val ID = 1
        private const val DAY_MS = 24 * 60 * 60 * 1000L

        /** 控えを作った後に呼ぶ。もう頼んであれば、間隔を数え直さないよう何もしない */
        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(ID) != null) return
            scheduler.schedule(
                JobInfo.Builder(ID, ComponentName(context, ContactsSyncJob::class.java))
                    .setPeriodic(DAY_MS)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .build()
            )
        }

        fun cancel(context: Context) = context.getSystemService(JobScheduler::class.java).cancel(ID)
    }
}
