package org.ippoan.support

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView

/**
 * 管理者の操作を、この携帯の指・ボタン・文字入力にする (ユーザー補助)。
 * 動かすのは [ShareService] が共有している間だけ。すべてメインスレッドで呼ぶ。
 */
class RemoteInputService : AccessibilityService() {
    companion object {
        /** 本人がユーザー補助をオンにしている間だけ在る */
        var instance: RemoteInputService? = null
            private set

        private const val TAP_MS = 50L
        private const val HOLD_MAX_MS = 10_000L
        private const val WHEEL_MS = 200L
        /** ホイール 1 回で送る、画面の高さに対する割合 */
        private const val WHEEL_DISTANCE = 0.2f
        private const val QUEUE_MAX = 5
        /** 横に送るときの指の両端 (画面の幅に対する割合)。端に寄せると OS の「戻る」になる */
        private const val SIDE_NEAR = 0.2f
        private const val SIDE_FAR = 0.8f
    }

    /** 置いている指の道筋。離したときに、置いていた時間でなぞり直す */
    private var path: Path? = null
    private var downAt = 0L

    private val waiting = ArrayDeque<GestureDescription>()
    private var playing = false
    private var badge: TextView? = null

    override fun onServiceConnected() {
        instance = this
        if (ShareService.isSharing) showBadge()
        ShareService.inputChanged()
    }

    override fun onDestroy() {
        hideBadge()
        if (instance === this) instance = null
        ShareService.inputChanged()
        super.onDestroy()
    }

    /** 画面の出来事は使わない */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    fun perform(command: RemoteCommand) {
        when (command) {
            is RemoteCommand.Touch -> touch(command)
            is RemoteCommand.Wheel -> wheel(command)
            is RemoteCommand.Type -> type(command.text)
            is RemoteCommand.Button -> when (command.id) {
                "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
                "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
                "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
                "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
                "camera" -> openCamera()
                "look_left" -> swipeSideways(SIDE_NEAR, SIDE_FAR)
                "look_right" -> swipeSideways(SIDE_FAR, SIDE_NEAR)
            }
        }
    }

    /** 携帯のカメラのアプリを開く (裏から画面を開けるのは、ユーザー補助がオンの間だけ) */
    private fun openCamera() {
        try {
            startActivity(
                Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: ActivityNotFoundException) {
            Log.w("RemoteInputService", "カメラのアプリが無い")
        }
    }

    private fun screen(): Point = Point().also {
        @Suppress("DEPRECATION") // 28 から同じ値が取れる口はこれだけ。ナビゲーションバーを含む画面全体
        getSystemService(WindowManager::class.java).defaultDisplay.getRealSize(it)
    }

    private fun touch(c: RemoteCommand.Touch) {
        val size = screen()
        val x = c.x * (size.x - 1)
        val y = c.y * (size.y - 1)
        if (c.finger == RemoteCommand.Finger.DOWN) {
            path = Path().apply { moveTo(x, y) }
            downAt = SystemClock.uptimeMillis()
            return
        }
        val p = path ?: return
        p.lineTo(x, y)
        if (c.finger == RemoteCommand.Finger.UP) {
            path = null
            play(p, (SystemClock.uptimeMillis() - downAt).coerceIn(TAP_MS, HOLD_MAX_MS))
        }
    }

    private fun wheel(c: RemoteCommand.Wheel) {
        val size = screen()
        val from = c.y.coerceIn(WHEEL_DISTANCE, 1 - WHEEL_DISTANCE)
        val to = if (c.down) from - WHEEL_DISTANCE else from + WHEEL_DISTANCE
        play(Path().apply {
            moveTo(c.x * (size.x - 1), from * (size.y - 1))
            lineTo(c.x * (size.x - 1), to * (size.y - 1))
        }, WHEEL_MS)
    }

    /** 画面の真ん中の高さで、横になぞる (ホームのページ・横に並ぶ一覧を送る) */
    private fun swipeSideways(from: Float, to: Float) {
        val size = screen()
        play(Path().apply {
            moveTo(from * (size.x - 1), size.y / 2f)
            lineTo(to * (size.x - 1), size.y / 2f)
        }, WHEEL_MS)
    }

    /** なぞっている途中に次を出すと OS が前のを取り消すので、順に出す。溜まりすぎた分は捨てる */
    private fun play(path: Path, durationMs: Long) {
        if (waiting.size >= QUEUE_MAX) return
        waiting.addLast(
            GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)).build()
        )
        next()
    }

    private fun next() {
        if (playing) return
        val gesture = waiting.removeFirstOrNull() ?: return
        playing = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = finished()
            override fun onCancelled(gestureDescription: GestureDescription?) = finished()
        }, null)
    }

    private fun finished() {
        playing = false
        next()
    }

    private fun type(text: String) {
        val field = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
        field.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        )
    }

    /** 共有中の印。画面が消えると映像も止まるので、出ている間は画面をつけておく */
    fun showBadge() {
        if (badge != null) return
        val view = TextView(this).apply {
            text = "画面を共有中"
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCCB71C1C.toInt())
            setPadding(16, 4, 16, 4)
            textSize = 12f
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL }
        getSystemService(WindowManager::class.java).addView(view, params)
        badge = view
    }

    /** 共有が終わった。印を消し、残っている操作を捨てる */
    fun hideBadge() {
        path = null
        waiting.clear()
        badge?.let { getSystemService(WindowManager::class.java).removeView(it) }
        badge = null
    }
}
