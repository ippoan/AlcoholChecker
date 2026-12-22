package com.example.alcoholchecker.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.alcoholchecker.service.UpdateCheckJob
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * `pairBluetooth` で登録した PC がつないできたら、BLE の広告を 8 秒だけ出す。
 * PC はその電波の強さを近さの目安にする (ippoan/alc-app#1228)。
 *
 * ACTION_ACL_CONNECTED は暗黙の broadcast の制限の例外なので、manifest の登録だけで届く。
 * 受信も広告の callback もメインスレッドで動く。
 */
class PresenceBeacon : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        @Suppress("DEPRECATION")
        val device =
            intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
        val address = device.address
        if (!PresenceStore.isRegisteredPc(context, address) || !isBonded(device)) return

        val power = context.getSystemService(PowerManager::class.java)
        val screenOn = power.isInteractive
        Log.i(
            TAG,
            "受信 ${SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())}" +
                " peer=..${address.takeLast(2)}" +
                " screen=${if (screenOn) "on" else "off"}" +
                " idle=${power.isDeviceIdleMode}"
        )
        if (callback != null) {
            Log.i(TAG, "無視 (広告中)")
        } else {
            advertise(context.applicationContext, address, screenOn, goAsync())
        }
        UpdateCheckJob.scheduleIfDue(context)
    }

    @SuppressLint("MissingPermission")
    private fun isBonded(device: BluetoothDevice): Boolean = try {
        device.bondState == BluetoothDevice.BOND_BONDED
    } catch (e: SecurityException) {
        Log.w(TAG, "BLUETOOTH_CONNECT の許可が無い")
        false
    }

    companion object {
        private const val TAG = "PresenceBeacon"
        private const val COMPANY_ID = 0xFFFF
        private const val ADVERTISE_MS = 8_000L
        private val main = Handler(Looper.getMainLooper())

        /** 広告中なら非 null。 */
        private var callback: AdvertiseCallback? = null

        /** "ALCP" + 携帯の ID 8 + SHA-256(PC のアドレス) の先頭 8 + 状態 1 (bit0 = 画面がついている) */
        private fun payload(id: ByteArray, pcAddress: String, screenOn: Boolean): ByteArray =
            "ALCP".toByteArray(Charsets.US_ASCII) + id +
                MessageDigest.getInstance("SHA-256")
                    .digest(pcAddress.toByteArray(Charsets.US_ASCII))
                    .copyOf(8) +
                (if (screenOn) 1 else 0).toByte()

        @SuppressLint("MissingPermission")
        private fun advertise(
            context: Context,
            pcAddress: String,
            screenOn: Boolean,
            pending: PendingResult
        ) {
            val startedAt = SystemClock.elapsedRealtime()
            fun since() = SystemClock.elapsedRealtime() - startedAt

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED
            ) {
                Log.w(TAG, "広告できない (BLUETOOTH_ADVERTISE の許可が無い)")
                pending.finish()
                return
            }
            val advertiser = context.getSystemService(BluetoothManager::class.java)
                ?.adapter?.bluetoothLeAdvertiser
            if (advertiser == null) {
                Log.w(TAG, "広告できない (advertiser が無い)")
                pending.finish()
                return
            }

            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(false)
                .build()
            val data = AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .addManufacturerData(COMPANY_ID, payload(PresenceStore.id(context), pcAddress, screenOn))
                .build()

            lateinit var stop: Runnable
            val cb = object : AdvertiseCallback() {
                override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                    Log.i(TAG, "広告開始 (受信から ${since()}ms)")
                }

                override fun onStartFailure(errorCode: Int) {
                    Log.w(TAG, "広告失敗 error=$errorCode (受信から ${since()}ms)")
                    // 止める側が先に動いていたら、終わりの処理は済んでいる
                    if (callback !== this) return
                    main.removeCallbacks(stop)
                    callback = null
                    pending.finish()
                }
            }
            stop = Runnable {
                try {
                    advertiser.stopAdvertising(cb)
                } catch (e: RuntimeException) { // 途中で Bluetooth がオフになった
                    Log.w(TAG, "stopAdvertising", e)
                }
                Log.i(TAG, "広告終了 (受信から ${since()}ms)")
                callback = null
                pending.finish()
            }
            try {
                advertiser.startAdvertising(settings, data, cb)
            } catch (e: RuntimeException) { // 権限なし・Bluetooth がオフ
                Log.w(TAG, "広告できない", e)
                pending.finish()
                return
            }
            callback = cb
            main.postDelayed(stop, ADVERTISE_MS)
        }
    }
}
