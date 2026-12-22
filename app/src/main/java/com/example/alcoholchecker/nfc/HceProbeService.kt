package com.example.alcoholchecker.nfc

import android.app.KeyguardManager
import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log

/**
 * 試験用 (ippoan/alc-app#1250)。読み取り機の SELECT AID に、画面の状態とプロセスの年齢だけを返す。
 * main thread で呼ばれるので、鍵・通信・ファイルには触らない。
 */
class HceProbeService : HostApduService() {

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        // 末尾の Le は有っても無くてもよい
        if (commandApdu == null || commandApdu.size < SELECT.size ||
            !commandApdu.copyOf(SELECT.size).contentEquals(SELECT)
        ) {
            return byteArrayOf(0x6A, 0x82.toByte())
        }

        val screenOn = getSystemService(PowerManager::class.java).isInteractive
        val locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked
        val state = (if (screenOn) 1 else 0) or (if (locked) 2 else 0)
        val upMs = (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())
            .coerceIn(0L, 65535L).toInt()

        Log.i(TAG, "answered")
        return byteArrayOf(
            0x01, // 版
            state.toByte(),
            (upMs shr 8).toByte(),
            upMs.toByte(),
            0x90.toByte(), 0x00
        )
    }

    override fun onDeactivated(reason: Int) = Unit

    private companion object {
        const val TAG = "HceProbe"

        /** SELECT のヘッダー + 長さ + AID (res/xml/apduservice.xml と同じ値) */
        val SELECT = byteArrayOf(
            0x00, 0xA4.toByte(), 0x04, 0x00, 0x08,
            0xF0.toByte(), 0x41, 0x4C, 0x43, 0x48, 0x43, 0x45, 0x01
        )
    }
}
