package com.example.alcoholchecker.nfc

import android.app.KeyguardManager
import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 試験用 (ippoan/alc-app#1250)。
 * - SELECT AID → 画面の状態とプロセスの年齢
 * - 80 20 00 00 20 <1 回限りのコード 32B> 00 → 仮の鍵の公開鍵 65B + 署名 (登録画面が見えているときだけ)
 * - 80 21 00 00 00 → 仮の鍵を本番の鍵にする
 * - 80 10 00 00 10 <乱数 16B> 00 → 鍵の番号 8B + 署名 (画面オフ・ロック中も答える)
 * main thread で呼ばれるので、鍵は別の thread で扱い、後から返す。
 */
class HceProbeService : HostApduService() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var worker: ExecutorService
    private lateinit var keys: TapKeys // worker だけで使う
    private var selected = false
    private var registering = false

    /** 離れるたびに進める。前のかざしの答えを、次のかざしに返さないため */
    private var session = 0

    override fun onCreate() {
        super.onCreate()
        worker = Executors.newSingleThreadExecutor()
        worker.execute { keys = TapKeys(this) }
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray? {
        val c = commandApdu ?: return NOT_FOUND
        // 末尾の Le は有っても無くてもよい
        if (c.size >= SELECT.size && c.copyOf(SELECT.size).contentEquals(SELECT)) {
            selected = true
            return state()
        }
        if (!selected) return NOT_FOUND
        if (c.size < 5 || c[0] != 0x80.toByte()) return UNKNOWN
        val data = (c[4].toInt() and 0xFF).let { if (c.size >= 5 + it) c.copyOfRange(5, 5 + it) else null }
            ?: return BAD_LENGTH
        when (c[1].toInt()) {
            0x20 -> {
                if (data.size != 32) return BAD_LENGTH
                val screen = TapSignal.listener ?: return REFUSED
                registering = true
                screen(TapSignal.State.READING)
                later { keys.begin(data) }
            }
            0x21 -> {
                if (!registering) return REFUSED
                later(onSent = {
                    registering = false
                    TapSignal.listener?.invoke(TapSignal.State.DONE)
                }) { if (keys.commit()) ByteArray(0) else null }
            }
            0x10 -> {
                if (data.size != 16) return BAD_LENGTH
                later { keys.answer(data) }
            }
            else -> return UNKNOWN
        }
        return null
    }

    override fun onDeactivated(reason: Int) {
        session++
        selected = false
        if (registering) {
            registering = false
            TapSignal.listener?.invoke(TapSignal.State.FAILED)
        }
    }

    /** null と失敗は 69 85 で返す */
    private fun later(onSent: () -> Unit = {}, work: () -> ByteArray?) {
        val mine = session
        worker.execute {
            val r = try {
                work()
            } catch (e: Exception) {
                Log.w(TAG, "key operation failed", e)
                null
            }
            main.post {
                if (mine != session) return@post
                sendResponseApdu(if (r == null) REFUSED else r + OK)
                if (r != null) onSent()
            }
        }
    }

    private fun state(): ByteArray {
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
            upMs.toByte()
        ) + OK
    }

    private companion object {
        const val TAG = "HceProbe"
        val OK = byteArrayOf(0x90.toByte(), 0x00)
        val NOT_FOUND = byteArrayOf(0x6A, 0x82.toByte())
        val REFUSED = byteArrayOf(0x69, 0x85.toByte())
        val BAD_LENGTH = byteArrayOf(0x67, 0x00)
        val UNKNOWN = byteArrayOf(0x6D, 0x00)

        /** SELECT のヘッダー + 長さ + AID (res/xml/apduservice.xml と同じ値) */
        val SELECT = byteArrayOf(
            0x00, 0xA4.toByte(), 0x04, 0x00, 0x08,
            0xF0.toByte(), 0x41, 0x4C, 0x43, 0x48, 0x43, 0x45, 0x01
        )
    }
}
