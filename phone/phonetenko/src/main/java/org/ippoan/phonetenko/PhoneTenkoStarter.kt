package org.ippoan.phonetenko

import android.app.job.JobParameters
import android.app.job.JobService
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 再起動・アプリの更新の後に始め直す。Bluetooth の入れ直しは、その後で何かの機器がつながったときに気付ける
 * (ACL_CONNECTED は manifest で受けられる例外)。どの action も OS だけが送れる。
 */
class PhoneTenkoStarter : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> PhoneTenko.ensure(context)
            BluetoothDevice.ACTION_ACL_CONNECTED -> PhoneTenko.ensureStarted(context)
        }
    }
}

/** 15 分ごとの最後の受け皿。待ち受けが残っているかは OS に聞けないので、毎回始め直す。 */
class PhoneTenkoJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        PhoneTenko.ensure(this)
        return false
    }

    override fun onStopJob(params: JobParameters): Boolean = false
}
