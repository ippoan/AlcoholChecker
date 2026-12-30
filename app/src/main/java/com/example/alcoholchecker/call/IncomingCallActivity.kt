package com.example.alcoholchecker.call

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.WindowManager
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import com.example.alcoholchecker.alarm.SeatAlarm
import com.example.alcoholchecker.databinding.ActivityIncomingCallBinding
import com.example.alcoholchecker.net.EnvironmentStore
import com.example.alcoholchecker.ui.webview.WebViewActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class IncomingCallActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "IncomingCallActivity"
        private const val EXTRA_ROOM_ID = "extra_room_id"
        private const val EXTRA_RING = "extra_ring"

        /** 通知の「出る」から開いた */
        const val EXTRA_ANSWER = "extra_answer"

        val VIBRATION = longArrayOf(0, 1000, 1000)

        private var current: IncomingCallActivity? = null

        @Volatile
        internal var visible = false
            private set

        /** @param ring 画面が鳴らす。通知が鳴らしているときは false */
        internal fun intent(ctx: Context, roomId: String, ring: Boolean): Intent =
            Intent(ctx, IncomingCallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_ROOM_ID, roomId)
                .putExtra(EXTRA_RING, ring)

        // 下の 3 つはメインスレッドから呼ぶ

        internal fun isOpen(roomId: String): Boolean = current?.call?.roomId == roomId

        internal fun close(roomId: String) {
            current?.takeIf { it.call?.roomId == roomId }?.let {
                it.stopRingtoneAndVibration()
                it.finish()
            }
        }

        internal fun silence() {
            current?.stopRingtoneAndVibration()
        }
    }

    private var call: IncomingCall? = null
    private lateinit var binding: ActivityIncomingCallBinding
    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        showOnLockScreen()

        binding = ActivityIncomingCallBinding.inflate(layoutInflater)
        setContentView(binding.root)

        current = this

        binding.textCallLabel.text = "遠隔点呼"

        binding.buttonAnswer.setOnClickListener {
            answerCall()
        }

        binding.buttonReject.setOnClickListener {
            rejectCall()
        }

        handleIntent()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent()
    }

    override fun onStart() {
        super.onStart()
        visible = true
    }

    override fun onStop() {
        visible = false
        super.onStop()
    }

    private fun handleIntent() {
        val call = intent.getStringExtra(EXTRA_ROOM_ID)?.let { IncomingCalls.find(this, it) }
        // 同じ着信の通知を押しただけなら、鳴らしたままにする
        if (call == null || call.roomId != this.call?.roomId) stopRingtoneAndVibration()
        this.call = call
        if (call == null) {
            // 開くまでの間に止まった
            finish()
            return
        }
        binding.textCallerName.text = call.callerName
        when {
            intent.getBooleanExtra(EXTRA_ANSWER, false) -> answerWhenUnlocked()
            intent.getBooleanExtra(EXTRA_RING, false) && !SeatAlarm.isRinging(this) -> startRingtoneAndVibration()
        }
    }

    /** 通知の「出る」。点呼の画面はロックの下に隠れるので、ロックが外れてから出る */
    private fun answerWhenUnlocked() {
        val keyguard = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        if (!keyguard.isKeyguardLocked) {
            answerCall()
            return
        }
        keyguard.requestDismissKeyguard(
            this,
            object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = answerCall()
            },
        )
    }

    private fun showOnLockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            val keyguardManager = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
            keyguardManager.requestDismissKeyguard(this, null)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** 携帯の着信の扱いに従う。マナーモードは振動だけ、サイレントは何も出さない */
    private fun startRingtoneAndVibration() {
        stopRingtoneAndVibration()
        val ringerMode = (getSystemService(AUDIO_SERVICE) as AudioManager).ringerMode
        if (ringerMode == AudioManager.RINGER_MODE_NORMAL) {
            try {
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ringtone = RingtoneManager.getRingtone(this, uri)?.apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isLooping = true
                    play()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to play ringtone", e)
            }
        }
        if (ringerMode == AudioManager.RINGER_MODE_SILENT) return

        try {
            val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build()
            vibrator = getSystemService(Vibrator::class.java)?.also {
                @Suppress("DEPRECATION") // 代わりの VibrationAttributes 版は API 33 から
                it.vibrate(VibrationEffect.createWaveform(VIBRATION, 0), attributes)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to vibrate", e)
        }
    }

    private fun stopRingtoneAndVibration() {
        ringtone?.stop()
        ringtone = null
        vibrator?.cancel()
        vibrator = null
    }

    private fun answerCall() {
        val call = call ?: return
        Log.d(TAG, "Call answered")
        IncomingCalls.dismiss(this, call.roomId)

        if (call.isTest) {
            Log.d(TAG, "Test call answered — dismissing other devices via FCM")
            sendFcmDismissTest()
            return
        }

        val roomId = call.roomId
        // Notify server so other devices dismiss their incoming call
        RoomWatcher.activeInstance?.notifyCallAnswered(roomId)
        Log.d(TAG, "Navigating to tenko room: $roomId")

        val navIntent = Intent(this, WebViewActivity::class.java).apply {
            action = WebViewActivity.ACTION_NAVIGATE_TENKO
            putExtra(WebViewActivity.EXTRA_ROOM_ID, roomId)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        }
        startActivity(navIntent)
    }

    private fun sendFcmDismissTest() {
        val prefs = getSharedPreferences("device_settings", Context.MODE_PRIVATE)
        val deviceId = prefs.getString("device_id", null)
        if (deviceId.isNullOrEmpty()) {
            Log.w(TAG, "No device_id — cannot send FCM dismiss")
            return
        }
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val url = java.net.URL("${EnvironmentStore.apiBase(this@IncomingCallActivity)}/api/devices/fcm-dismiss-test")
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.doOutput = true
                val body = """{"device_id":"$deviceId"}"""
                conn.outputStream.use { it.write(body.toByteArray()) }
                val code = conn.responseCode
                Log.w(TAG, "FCM dismiss test: HTTP $code")
                conn.disconnect()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send FCM dismiss test", e)
            }
        }
    }

    private fun rejectCall() {
        Log.d(TAG, "Call rejected")
        call?.let { IncomingCalls.dismiss(this, it.roomId) }
    }

    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
        stopRingtoneAndVibration()
    }
}
