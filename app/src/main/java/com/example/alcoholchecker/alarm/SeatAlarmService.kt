package com.example.alcoholchecker.alarm

import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import com.example.alcoholchecker.R
import java.io.IOException

/** 席の警報の音と振動を、すべての席が止まるまで出し続ける。手本は ippoan/night-ring の AlarmService。 */
class SeatAlarmService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val tickAgain = Runnable { tick() }
    private var lastStartId = 0
    private var player: MediaPlayer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var sounding = false
    private var renewAt = 0L
    private var logAudio = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        // 通知の種類が未登録のまま startForeground すると、アプリごと落ちる
        SeatAlarmNotifications.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        try {
            startForeground(SeatAlarmNotifications.ID_SERVICE, SeatAlarmNotifications.service(this))
        } catch (e: RuntimeException) {
            // OS が落ちたサービスを起こし直したときにも断られることがある。予約が後で鳴らし直す
            Log.e(TAG, "not allowed in foreground", e)
            if (SeatAlarm.isRinging(this)) {
                SeatAlarmTimer.set(this, RENEW_MS)
                SeatAlarmNotifications.setSoundFallback(this, true)
            }
            stopSelf()
            return START_NOT_STICKY
        }
        tick()
        return START_STICKY
    }

    private fun tick() {
        handler.removeCallbacks(tickAgain)
        if (!SeatAlarm.isRinging(this)) return shutdown()
        SeatAlarm.showScreen(this)
        sound()
        handler.postDelayed(tickAgain, TICK_MS)
    }

    private fun sound() {
        val now = SystemClock.elapsedRealtime()
        if (!sounding || now >= renewAt) {
            renewAt = now + RENEW_MS
            // プロセスごと落ちても 1 分以内に鳴り直す
            SeatAlarmTimer.set(this, 2 * RENEW_MS)
            val lock = wakeLock ?: getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "alcoholchecker:seat-alarm")
                .apply { setReferenceCounted(false) }
                .also { wakeLock = it }
            lock.acquire(10 * 60_000L)
        }
        if (!sounding) {
            sounding = true
            SeatAlarm.raiseVolume(this)
            @Suppress("DEPRECATION") // 代わりの VibrationAttributes 版は API 33 から
            getSystemService(Vibrator::class.java)
                .vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 400), 0), ATTRIBUTES)
        }
        if (player?.isPlaying == true) {
            if (logAudio) logAudioState()
        } else {
            player?.release()
            player = createPlayer()
            logAudio = player != null
            // 音が出せないときは、鳴り続ける通知で代える
            SeatAlarmNotifications.setSoundFallback(this, player == null)
        }
    }

    /** OS に無音にされても isPlaying は真のことがある。出口が決まった次の回に 1 行残し、実機で見分ける */
    private fun logAudioState() {
        logAudio = false
        val am = getSystemService(AudioManager::class.java)
        val stream = AudioManager.STREAM_ALARM
        val route = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) player?.routedDevice?.type?.toString() else "?"
        Log.i(
            TAG,
            "audio volume=${am.getStreamVolume(stream)}/${am.getStreamMaxVolume(stream)} " +
                "muted=${am.isStreamMute(stream)} route=${route ?: "none"}",
        )
    }

    private fun createPlayer(): MediaPlayer? {
        val mp = MediaPlayer()
        return try {
            mp.setAudioAttributes(ATTRIBUTES)
            resources.openRawResourceFd(R.raw.seat_alarm)
                .use { mp.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
            mp.isLooping = true
            mp.setOnErrorListener { _, what, extra ->
                Log.e(TAG, "player error $what/$extra")
                player?.release()
                player = null
                handler.removeCallbacks(tickAgain)
                handler.postDelayed(tickAgain, 1_000)
                true
            }
            mp.prepare()
            mp.start()
            Log.i(TAG, "sound playing")
            mp
        } catch (e: IOException) {
            Log.e(TAG, "sound failed", e); mp.release(); null
        } catch (e: RuntimeException) {
            Log.e(TAG, "sound failed", e); mp.release(); null
        }
    }

    private fun silence() {
        if (sounding) Log.i(TAG, "sound stopped")
        sounding = false
        player?.release()
        player = null
        getSystemService(Vibrator::class.java).cancel()
        wakeLock?.release()
        wakeLock = null
    }

    private fun shutdown() {
        handler.removeCallbacks(tickAgain)
        silence()
        // 次の開始要求が来ていれば止まらず、その要求が鳴らし直す
        if (stopSelfResult(lastStartId)) stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tickAgain)
        silence()
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TICK_MS = 3_000L
        private const val RENEW_MS = 30_000L
        private val ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        private var instance: SeatAlarmService? = null

        /** メインスレッドから呼ぶ。開始要求が処理される前なら何もしない (その要求が状態を見て自分で止まる) */
        internal fun stop() {
            instance?.shutdown()
        }
    }
}
