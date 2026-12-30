package com.example.alcoholchecker.alarm

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.window.OnBackInvokedDispatcher
import com.example.alcoholchecker.databinding.ActivitySeatAlarmBinding

/** 席の警報の画面。ロック中でも全画面で出る (全画面の通知から開く)。 */
class SeatAlarmActivity : Activity() {
    private lateinit var binding: ActivitySeatAlarmBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // 戻るでは閉じない。止めるだけ
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) {}
        }
        binding = ActivitySeatAlarmBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.stopButton.setOnClickListener { SeatAlarm.dismiss(this) }
        current = this
    }

    override fun onStart() {
        super.onStart()
        visible = true
    }

    override fun onStop() {
        visible = false
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        // 開くまでの間に止められた
        if (SeatAlarm.isRinging(this)) render() else finishAndRemoveTask()
    }

    @Deprecated("Android 12 以前の戻るボタン")
    @Suppress("OVERRIDE_DEPRECATION", "MissingSuperCall")
    override fun onBackPressed() = Unit

    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }

    private fun render() {
        val state = SeatAlarmStore(this).state
        binding.title.text = SeatAlarm.title(state)
        binding.seatNames.text = state.describe()
    }

    companion object {
        private var current: SeatAlarmActivity? = null

        @Volatile
        internal var visible = false
            private set

        internal fun close() {
            current?.finishAndRemoveTask()
        }

        internal fun refresh() {
            current?.render()
        }

        internal fun intent(ctx: Context): Intent = Intent(ctx, SeatAlarmActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION)
    }
}
