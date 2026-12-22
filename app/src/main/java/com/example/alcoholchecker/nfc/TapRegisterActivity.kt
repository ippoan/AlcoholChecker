package com.example.alcoholchecker.nfc

import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import com.example.alcoholchecker.R
import com.example.alcoholchecker.databinding.ActivityTapRegisterBinding
import com.example.alcoholchecker.nfc.TapSignal.State

/**
 * 試験用 (ippoan/alc-app#1250)。QR のリンクから開き、「当ててください」だけを出す。
 * 登録の進みを、画面・振動・音で知らせる。鍵のやり取りは HceProbeService。
 * 点呼の画面 (WebView) とは別の task なので、そちらが開いていても使える。
 */
class TapRegisterActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTapRegisterBinding
    private var tone: ToneGenerator? = null
    private var state = State.WAITING

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTapRegisterBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (savedInstanceState?.getBoolean(KEY_DONE) == true) state = State.DONE
        render()
    }

    /** もう一度 QR を読んだら、最初の表示に戻す */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        state = State.WAITING
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_DONE, state == State.DONE)
    }

    override fun onStart() {
        super.onStart()
        TapSignal.listener = ::onState
    }

    override fun onStop() {
        TapSignal.listener = null
        super.onStop()
    }

    override fun onDestroy() {
        tone?.release()
        super.onDestroy()
    }

    private fun onState(next: State) {
        state = next
        render()
        when (next) {
            State.DONE -> notify(300, ToneGenerator.TONE_PROP_ACK)
            State.FAILED -> notify(100, ToneGenerator.TONE_PROP_NACK)
            else -> Unit
        }
        Log.i(TAG, "state=$next")
    }

    private fun notify(ms: Long, sound: Int) {
        getSystemService(Vibrator::class.java)
            ?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        // 音を出せない機種・状態でも、画面と振動で分かる
        try {
            val t = tone ?: ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100).also { tone = it }
            t.startTone(sound, 300)
        } catch (e: RuntimeException) {
            Log.w(TAG, "tone failed", e)
        }
    }

    private fun render() {
        val (color, title, note) = when (state) {
            State.WAITING -> Triple(R.color.tap_waiting, R.string.tap_waiting_title, R.string.tap_waiting_note)
            State.READING -> Triple(R.color.tap_waiting, R.string.tap_reading_title, R.string.tap_reading_note)
            State.DONE -> Triple(R.color.tap_done, R.string.tap_done_title, R.string.tap_done_note)
            State.FAILED -> Triple(R.color.tap_failed, R.string.tap_failed_title, R.string.tap_failed_note)
        }
        binding.root.setBackgroundColor(getColor(color))
        binding.mark.text = if (state == State.DONE) "✓" else ""
        binding.title.setText(title)
        binding.note.setText(note)
    }

    private companion object {
        const val TAG = "TapRegister"
        const val KEY_DONE = "done"
    }
}
