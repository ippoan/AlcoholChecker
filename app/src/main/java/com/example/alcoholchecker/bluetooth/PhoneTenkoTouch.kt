package com.example.alcoholchecker.bluetooth

import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.widget.Toast

/**
 * 「携帯で点呼」の試験版 (ippoan/alc-app#1237): 机のチップに触れたら、短い scan で端末の呼びを聞いてすぐ答える。
 * いつもの待ち受け ([PhoneTenko]) は止めない。
 *
 * メインスレッドから呼ぶ。scan の callback もメインスレッドで動く。
 */
object PhoneTenkoTouch {
    private const val TAG = "PhoneTenkoTouch"
    private const val LISTEN_MS = 5_000L
    private const val VIBRATE_MS = 80L

    private class Listening(
        val context: Context,
        val scanner: BluetoothLeScanner,
        val callback: ScanCallback,
        var onEnd: () -> Unit
    )

    private val main = Handler(Looper.getMainLooper())
    private var listening: Listening? = null
    private val timeout = Runnable { fail("端末の電波が見つかりません") }

    /** 机のチップに触れて届いた intent か。前面の画面は、社員証などとして読む前にこれで見分ける。 */
    fun isChip(intent: Intent): Boolean {
        @Suppress("DEPRECATION")
        val message = intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES)?.firstOrNull() as? NdefMessage
        return PhoneTenkoRules.isChip(intent.type, message?.records?.firstOrNull()?.toMimeType())
    }

    /** @param onEnd 答え始めた・答えられなかったときに 1 回呼ぶ */
    @SuppressLint("MissingPermission")
    fun start(context: Context, onEnd: () -> Unit = {}) {
        val c = context.applicationContext
        val touchedAt = SystemClock.elapsedRealtime()
        // アプリが止まっていたときは、触れてからここまでにプロセスの起動の時間も掛かっている
        Log.i(TAG, "触れた (プロセスの起動から ${touchedAt - Process.getStartElapsedRealtime()}ms)")

        listening?.let { // まだ聞いている。scan は増やさず、聞く時間だけ延ばす
            val before = it.onEnd
            it.onEnd = onEnd
            restartTimeout()
            before()
            return
        }

        val scanner = c.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
        val refusal = PhoneTenko.touchProblem(c) ?: when {
            scanner == null -> "スマホの Bluetooth をオンにしてください"
            !BleScanBudget.shared.tryTouch(touchedAt) -> "少し待ってから、もう一度触れてください"
            else -> null
        }
        if (refusal != null || scanner == null) {
            end(c, refusal, onEnd)
            return
        }

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val current = listening
                if (current?.callback !== this) return // 止めた後に届いた分
                val value = PhoneTenko.heardValue(result) ?: return
                stopListening()
                Log.i(TAG, "呼びを聞いた ${SystemClock.elapsedRealtime() - touchedAt}ms")
                PhoneTenkoAnswer.answerTouch(c, value, touchedAt) { started ->
                    Log.i(TAG, "触れてから答え${if (started) "開始" else "失敗"}まで ${SystemClock.elapsedRealtime() - touchedAt}ms")
                    end(c, if (started) null else "答えられませんでした。もう一度触れてください", current.onEnd)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "scan 失敗 error=$errorCode")
                if (listening?.callback === this) fail("少し待ってから、もう一度触れてください")
            }
        }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(listOf(PhoneTenko.callFilter()), settings, callback)
        } catch (e: RuntimeException) { // 権限なし・Bluetooth がオフ
            Log.w(TAG, "scan を始められない (${e.javaClass.simpleName})")
            end(c, "スマホの Bluetooth をオンにしてください", onEnd)
            return
        }
        listening = Listening(c, scanner, callback, onEnd)
        restartTimeout()
    }

    /** [onEnd] で始めた分をまだ聞いていれば、黙ってやめる。 */
    internal fun cancel(onEnd: () -> Unit) {
        if (listening?.onEnd === onEnd) stopListening()
    }

    private fun restartTimeout() {
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, LISTEN_MS)
    }

    @SuppressLint("MissingPermission")
    private fun stopListening() {
        main.removeCallbacks(timeout)
        val current = listening ?: return
        listening = null
        try {
            current.scanner.stopScan(current.callback)
        } catch (e: RuntimeException) { // 途中で Bluetooth がオフになった
            Log.w(TAG, "stopScan (${e.javaClass.simpleName})")
        }
    }

    private fun fail(message: String) {
        val current = listening ?: return
        stopListening()
        end(current.context, message, current.onEnd)
    }

    /** 答え始めたら ([problem] が null) 短く振動し、だめなら理由を出す。画面が残っているうちに行う。 */
    private fun end(c: Context, problem: String?, onEnd: () -> Unit) {
        if (problem == null) {
            c.getSystemService(Vibrator::class.java)
                ?.vibrate(VibrationEffect.createOneShot(VIBRATE_MS, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            Log.i(TAG, "答えない: $problem")
            Toast.makeText(c, problem, Toast.LENGTH_LONG).show()
        }
        onEnd()
    }
}

/**
 * チップに触れたときに OS が起こす、透明の画面。答え始めるか、だめと分かるまで残る
 * (画面が無いと、振動と文を OS に止められることがある)。
 */
class PhoneTenkoTouchActivity : Activity() {
    private val end: () -> Unit = { finish() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // ほかのアプリからも起こせるので、チップの形でなければ何もしない
        if (PhoneTenkoTouch.isChip(intent)) PhoneTenkoTouch.start(this, end) else finish()
    }

    override fun onStop() {
        super.onStop()
        PhoneTenkoTouch.cancel(end)
        finish()
    }
}
