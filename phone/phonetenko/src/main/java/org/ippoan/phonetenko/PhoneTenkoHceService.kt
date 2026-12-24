package org.ippoan.phonetenko

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors

/**
 * 点呼端末の読み取り機にかざされたときの答え (ippoan/alc-app#1250)。形は [PhoneTenkoApdu]。
 *
 * 命令はメインスレッドで届く。端末の待ちは 1 往復 300 ms で、Keystore はそれを止めうるので、鍵の読み込みと
 * 署名は [worker] で行う。[worker] は 1 本なので、署名は SELECT で始めた読み込みの後に続く。
 */
class PhoneTenkoHceService : HostApduService() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    /** この接続で SELECT を受けたか。[turn] とともにメインスレッドだけで触る。 */
    private var selected = false

    /** 命令が届くか接続が切れるたびに進む。進んだ後にできた答えは送らない。 */
    private var turn = 0

    override fun onCreate() {
        super.onCreate()
        // かざして初めてプロセスが起きたときは、SELECT が届くより前に読み始められる
        worker.execute { PhoneTenkoStore.load(this) }
    }

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray? {
        turn++
        return when (val command = PhoneTenkoApdu.parse(commandApdu, selected)) {
            is PhoneTenkoApdu.Command.Select -> {
                selected = true
                worker.execute { PhoneTenkoStore.load(this) }
                PhoneTenkoApdu.OK
            }
            is PhoneTenkoApdu.Command.Sign -> {
                sign(command, turn)
                null // 答えは後から sendResponseApdu で返す
            }
            is PhoneTenkoApdu.Command.Reject -> command.response
        }
    }

    private fun sign(command: PhoneTenkoApdu.Command.Sign, asked: Int) {
        val startedAt = SystemClock.elapsedRealtime()
        worker.execute {
            val registration = PhoneTenkoStore.load(this)
            val answer = try {
                registration?.let { PhoneTenkoApdu.answer(command, PhoneTenko.phoneStatus(this), it::hmac) }
            } catch (e: Exception) { // Keystore の失敗
                Log.w(TAG, "署名できない (${e.javaClass.simpleName})")
                null
            }
            main.post {
                if (asked != turn) return@post
                // 登録を消すのもメインスレッド。署名の間に消された・替わった登録では答えない
                val valid = answer != null && PhoneTenkoStore.load(this) === registration
                sendResponseApdu(if (valid) answer else PhoneTenkoApdu.NOT_READY)
                Log.i(TAG, "${if (valid) "答えた" else "答えられない"} ms=${SystemClock.elapsedRealtime() - startedAt}")
            }
        }
    }

    override fun onDeactivated(reason: Int) {
        turn++
        selected = false
    }

    override fun onDestroy() {
        turn++
        worker.shutdown()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "PhoneTenkoHce"
    }
}
