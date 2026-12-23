package org.ippoan.remotesupport

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import org.ippoan.remotesupport.databinding.ActivityMainBinding
import kotlin.concurrent.thread

/** 登録 (管理者の承認) と、共有の開始・終了。 */
class MainActivity : Activity() {
    private companion object {
        const val TAG = "MainActivity"
        const val REQUEST_SCREEN = 1
        const val ACTION_SHARE = "org.ippoan.remotesupport.action.SHARE"
        const val POLL_RETRY_MS = 5_000L
    }

    private lateinit var binding: ActivityMainBinding
    private val main = Handler(Looper.getMainLooper())
    private var pairing: Account.Pairing? = null
    private var starting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.action.setOnClickListener {
            when {
                ShareService.isSharing -> ShareService.stop(this)
                Account.isRegistered(this) -> requestScreen()
                else -> register()
            }
        }
        binding.inputSettings.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: ActivityNotFoundException) {
                ShareService.notice = "設定の画面を開けません。携帯の設定の「ユーザー補助」から開いてください"
                render()
            }
        }
        // 共有中の印を通知に出すため。断っても共有はできる
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        else if (savedInstanceState == null) shareIfAsked(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        shareIfAsked(intent)
    }

    /** 社員アプリの「サポートを受ける」から開かれた。登録済みなら、そのまま共有の許可を求める */
    private fun shareIfAsked(intent: Intent) {
        if (intent.action == ACTION_SHARE && Account.isRegistered(this) && !ShareService.isSharing) requestScreen()
    }

    override fun onStart() {
        super.onStart()
        ShareService.onChange = ::render
        render()
    }

    override fun onStop() {
        ShareService.onChange = null
        super.onStop()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        pairing = null
        super.onDestroy()
    }

    private fun requestScreen() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_SCREEN)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_SCREEN && resultCode == RESULT_OK && data != null) ShareService.start(this, data)
    }

    private fun register() {
        if (starting) return
        starting = true
        ShareService.notice = null
        thread {
            val started = try {
                Account.startPairing()
            } catch (e: Exception) {
                Log.w(TAG, "登録を始められない (${e.javaClass.simpleName})")
                null
            }
            main.post {
                starting = false
                pairing = started
                if (started == null) ShareService.notice = "通信できませんでした。もう一度押してください"
                else main.postDelayed({ poll(started) }, started.intervalMs)
                render()
            }
        }
    }

    private fun poll(current: Account.Pairing) {
        thread {
            val result = try {
                Account.pollPairing(applicationContext, current)
            } catch (e: Exception) {
                Log.w(TAG, "承認を確かめられない (${e.javaClass.simpleName})")
                Account.PairResult.PENDING
            }
            main.post {
                if (pairing !== current) return@post
                when (result) {
                    Account.PairResult.PENDING ->
                        main.postDelayed({ poll(current) }, maxOf(current.intervalMs, POLL_RETRY_MS))
                    Account.PairResult.APPROVED -> pairing = null
                    Account.PairResult.EXPIRED -> {
                        pairing = null
                        ShareService.notice = "確認コードの期限が切れました。もう一度押してください"
                    }
                }
                render()
            }
        }
    }

    private fun render() {
        val code = pairing?.userCode
        val sharing = ShareService.isSharing
        val registered = Account.isRegistered(this)
        val state = when {
            code != null -> "システム管理者に、この確認コードを伝えてください。承認されると自動で進みます"
            !registered -> "はじめに、この携帯を登録してください"
            sharing && ShareService.isWatched -> "管理者がこの画面を見ています"
            sharing -> "共有しています。管理者を待っています"
            else -> "登録済みです。管理者に頼まれたら、下のボタンを押してください"
        }
        binding.status.text = listOfNotNull(ShareService.notice, state).joinToString("\n\n")
        binding.code.text = code
        binding.code.show(code != null)
        binding.action.show(code == null)
        binding.action.setText(
            when {
                sharing -> R.string.stop_share
                registered -> R.string.start_share
                else -> R.string.register
            }
        )
        val canControl = RemoteInputService.instance != null
        binding.input.show(registered)
        binding.input.text = if (canControl) "管理者の操作: できます (共有している間だけ)"
        else "管理者の操作: まだできません。設定の「ユーザー補助」で「${getString(R.string.app_name)}」をオンにしてください"
        binding.inputSettings.show(registered && !canControl)
    }

    private fun View.show(visible: Boolean) {
        visibility = if (visible) View.VISIBLE else View.GONE
    }
}
