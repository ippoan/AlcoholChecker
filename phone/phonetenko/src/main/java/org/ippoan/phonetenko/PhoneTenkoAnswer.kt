package org.ippoan.phonetenko

import android.annotation.SuppressLint
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.security.SecureRandom

/** 気付きの配信の宛先。気付くたびに 8 秒答える。受信も広告の callback もメインスレッドで動く。 */
class PhoneTenkoAnswer : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val c = context.applicationContext
        val error = intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, 0)
        if (error != 0) {
            PhoneTenko.onScanError(error)
            return
        }
        @Suppress("DEPRECATION")
        val latest = intent
            .getParcelableArrayListExtra<ScanResult>(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT)
            ?.maxByOrNull { it.timestampNanos } ?: return
        val value = PhoneTenkoProtocol.parseCall(
            latest.scanRecord?.getManufacturerSpecificData(BleAdvertise.COMPANY_ID)
        ) ?: return
        val now = SystemClock.elapsedRealtime()
        // 配信は溜まることがある。端末が止めた後まで答え続けないよう、古いものは捨てる
        if (now - latest.timestampNanos / 1_000_000 > STALE_MS) return
        if (endAt - now > EXTEND_MS) return // 答えている途中で、まだ十分残っている
        val registration = PhoneTenkoStore.load(c) ?: return
        answer(c, registration, value, goAsync())
    }

    private fun answer(
        c: Context,
        registration: PhoneTenkoRegistration,
        value: ByteArray,
        pending: PendingResult
    ) {
        var finished = false
        fun finish() {
            if (!finished) pending.finish()
            finished = true
        }

        val payload = try {
            PhoneTenkoProtocol.answer(
                value,
                PhoneTenko.phoneStatus(c),
                ByteArray(PhoneTenkoProtocol.NONCE_LENGTH).also { SecureRandom().nextBytes(it) },
                registration::hmac
            )
        } catch (e: Exception) { // Keystore の失敗
            Log.w(TAG, "署名できない (${e.javaClass.simpleName})")
            finish()
            return
        }

        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                Log.i(TAG, "答え開始")
                finish()
            }

            override fun onStartFailure(errorCode: Int) {
                Log.w(TAG, "答え失敗 error=$errorCode")
                if (callback === this) endAt = 0
                finish()
            }
        }
        stop() // 残り少ない前の答え
        // 止めるのは OS。この後プロセスが凍っても 8 秒で終わる
        advertiser = BleAdvertise.start(c, TAG, payload, ANSWER_MS, cb)
        if (advertiser == null) {
            finish()
            return
        }
        callback = cb
        endAt = SystemClock.elapsedRealtime() + ANSWER_MS
        // 広告が始まるまでは寝かせない。終わりまでは待たない (次の配信が詰まるため)
        main.postDelayed({ finish() }, START_WAIT_MS)
    }

    companion object {
        private const val TAG = "PhoneTenkoAnswer"
        private const val ANSWER_MS = 8_000

        /** 残りがこれを切ってから気付いたら、もう 8 秒出し直す。 */
        private const val EXTEND_MS = 2_000L
        private const val STALE_MS = 3_000L
        private const val START_WAIT_MS = 1_500L
        private val main = Handler(Looper.getMainLooper())
        private var advertiser: BluetoothLeAdvertiser? = null
        private var callback: AdvertiseCallback? = null
        private var endAt = 0L

        /** 出している答えを止める。 */
        @SuppressLint("MissingPermission")
        internal fun stop() {
            try {
                callback?.let { advertiser?.stopAdvertising(it) }
            } catch (e: RuntimeException) { // 途中で Bluetooth がオフになった
                Log.w(TAG, "stopAdvertising (${e.javaClass.simpleName})")
            }
            advertiser = null
            callback = null
            endAt = 0
        }
    }
}
