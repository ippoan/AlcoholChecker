package com.example.alcoholchecker.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

/** BLE の広告を始める所。[PresenceBeacon] (スマホでログイン) と [PhoneTenko] (携帯で点呼) が共通で使う。 */
internal object BleAdvertise {
    const val COMPANY_ID = 0xFFFF

    /**
     * @param timeoutMs OS が広告を止めるまでの時間。0 なら呼び出し側が止める
     * @return 広告を頼めたら止めるための advertiser。頼めなければ null ([callback] は呼ばれない)
     */
    @SuppressLint("MissingPermission")
    fun start(
        context: Context,
        tag: String,
        payload: ByteArray,
        timeoutMs: Int,
        callback: AdvertiseCallback
    ): BluetoothLeAdvertiser? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(tag, "広告できない (BLUETOOTH_ADVERTISE の許可が無い)")
            return null
        }
        val advertiser = context.getSystemService(BluetoothManager::class.java)
            ?.adapter?.bluetoothLeAdvertiser
        if (advertiser == null) {
            Log.w(tag, "広告できない (advertiser が無い)")
            return null
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .setTimeout(timeoutMs)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(COMPANY_ID, payload)
            .build()
        return try {
            advertiser.startAdvertising(settings, data, callback)
            advertiser
        } catch (e: RuntimeException) { // 権限なし・Bluetooth がオフ
            Log.w(tag, "広告できない", e)
            null
        }
    }
}
