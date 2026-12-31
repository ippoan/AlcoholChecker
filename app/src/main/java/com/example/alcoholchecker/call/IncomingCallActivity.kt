package com.example.alcoholchecker.call

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.View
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

        /** 通知の「出る」から開いた */
        const val EXTRA_ANSWER = "extra_answer"

        val VIBRATION = longArrayOf(0, 1000, 1000)

        private var current: IncomingCallActivity? = null

        @Volatile
        internal var visible = false
            private set

        internal fun intent(ctx: Context, roomId: String): Intent =
            Intent(ctx, IncomingCallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_ROOM_ID, roomId)

        // 下の 4 つはメインスレッドから呼ぶ

        internal fun isOpen(roomId: String): Boolean = current?.call?.roomId == roomId

        internal fun close(roomId: String) {
            current?.takeIf { it.call?.roomId == roomId }?.let {
                it.stopRingtoneAndVibration()
                it.finish()
            }
        }

        /** 後から分かった氏名に、文だけを替える。鳴らし方には触らない */
        internal fun showCaller(roomId: String, name: String) {
            current?.takeIf { it.call?.roomId == roomId }?.let { it.binding.textCallerName.text = name }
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

        // 横向きは低いので、氏名がボタンに重ならないよう絵を出さない
        if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            binding.iconCaller.visibility = View.GONE
        }

        binding.buttonAnswer.setOnClickListener {
            answerCall()
        }

        binding.buttonReject.setOnClickListener {
            rejectCall()
        }

        // 回転で作り直されたときは、もう一度「出る」にしない
        handleIntent(answer = savedInstanceState == null && intent.getBooleanExtra(EXTRA_ANSWER, false))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(answer = intent.getBooleanExtra(EXTRA_ANSWER, false))
    }

    override fun onStart() {
        super.onStart()
        visible = true
    }

    override fun onStop() {
        visible = false
        super.onStop()
    }

    private fun handleIntent(answer: Boolean) {
        val call = intent.getStringExtra(EXTRA_ROOM_ID)?.let { IncomingCalls.find(this, it) }
        if (call == null || call.roomId != this.call?.roomId) stopRingtoneAndVibration()
        this.call = call
        if (call == null) {
            // 開くまでの間に止まった
            finish()
            return
        }
        binding.textCallLabel.text = CallKind.of(call.roomId).label
        binding.textCallerName.text = call.callerName
        when {
            answer -> answerWhenUnlocked(call)
            // どちらが鳴らすかは intent でなく着信の記録で決める。通知を押しても・回転しても変わらない
            !call.screenRings -> stopRingtoneAndVibration()
            vibrator == null && ringtone == null -> startRingtoneAndVibration()
        }
    }

    /** 通知の「出る」。点呼の画面はロックの下に隠れるので、ロックが外れてから出る */
    private fun answerWhenUnlocked(call: IncomingCall) {
        val keyguard = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        if (!keyguard.isKeyguardLocked) {
            answerCall()
            return
        }
        // 解除に手間取っても不在にしない
        stopRingtoneAndVibration()
        IncomingCalls.end(this, call.roomId, CallEnd.ANSWERED, closeScreen = false)
        keyguard.requestDismissKeyguard(
            this,
            object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = answerCall()

                // 解除を頼めなかった。先に進めておけば、自分で解除したときに点呼の画面が出ている
                override fun onDismissError() = answerCall()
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
        IncomingCalls.end(this, call.roomId, CallEnd.ANSWERED)

        if (call.isTest) {
            Log.d(TAG, "Test call answered — dismissing other devices via FCM")
            sendFcmDismissTest()
            return
        }

        val roomId = call.roomId
        // Notify server so other devices dismiss their incoming call
        RoomWatcher.notifyCallAnswered(roomId)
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
        call?.let { IncomingCalls.end(this, it.roomId, CallEnd.REJECTED) }
    }

    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
        stopRingtoneAndVibration()
    }
}
