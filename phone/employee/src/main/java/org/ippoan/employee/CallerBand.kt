package org.ippoan.employee

import android.content.Context
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.TextView

/**
 * 鳴っている間だけ、着信の画面の上に名前の帯を重ねる。画面が消えているときの着信は電話のアプリが全画面で開き、
 * 通知が隠れるため (2026-12-26、Pixel 7a)。「他のアプリの上に重ねて表示」を許可した携帯だけで出る。
 * メインスレッドで呼ぶ。
 */
internal object CallerBand {
    private const val TAG = "CallerBand"
    private const val CHECK_MS = 300L
    private const val LIMIT_MS = 60_000L

    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private var close: (() -> Unit)? = null

    fun isAllowed(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun show(service: Context, contact: Contact) {
        close?.invoke()
        if (!isAllowed(service)) return
        // サービスは答えるとすぐ片付けられるので、アプリの context で出す
        val context = service.applicationContext
        val windows = context.getSystemService(WindowManager::class.java)
        val audio = context.getSystemService(AudioManager::class.java)
        val view = LayoutInflater.from(context).inflate(R.layout.caller_band, null)
        view.findViewById<TextView>(R.id.band_name).text = context.getString(R.string.caller_by_app, contact.name)
        view.findViewById<TextView>(R.id.band_kana).apply {
            text = contact.kana
            visibility = if (contact.kana == null) View.GONE else View.VISIBLE
        }
        try {
            windows.addView(view, layout())
        } catch (e: RuntimeException) { // 許可の直後などに OS が断ることがある。通知は別に出ている
            Log.w(TAG, "帯を出せない (${e.javaClass.simpleName})")
            return
        }
        var rang = false
        var left = LIMIT_MS / CHECK_MS
        val check = object : Runnable {
            override fun run() {
                val mode = audio.mode
                if (mode == AudioManager.MODE_RINGTONE) rang = true
                if (isOver(mode, rang) || --left <= 0) close?.invoke() else handler.postDelayed(this, CHECK_MS)
            }
        }
        close = {
            close = null
            handler.removeCallbacks(check)
            windows.removeView(view)
        }
        view.setOnClickListener { close?.invoke() }
        handler.postDelayed(check, CHECK_MS)
    }

    /**
     * 鳴り終わったか。電話の状態を読む許可を足さずに、音の状態で見る。鳴り始める前に出すので、
     * 「ふつう」に戻ったと見るのは一度鳴った後だけ
     */
    internal fun isOver(mode: Int, rang: Boolean) = when (mode) {
        AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION -> true
        AudioManager.MODE_RINGTONE -> false
        else -> rang
    }

    /** 上の名前・番号と、下の応答のボタンを隠さないよう、真ん中に置く */
    private fun layout() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT
    ).apply { gravity = Gravity.CENTER }
}
