package org.ippoan.support

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.accessibility.AccessibilityManager
import org.ippoan.support.databinding.ActivitySupportBinding
import kotlin.concurrent.thread

/** 「サポートを受ける」の画面。使うための承認 (1 回だけ) と、共有の開始・終了。 */
class SupportActivity : Activity() {
    companion object {
        /** 本人がユーザー補助をオンにしているか。起動の直後は [RemoteInputService.instance] がまだ無いことがあるので、設定を読む */
        fun isInputAllowed(context: Context): Boolean =
            context.getSystemService(AccessibilityManager::class.java)
                .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { it.resolveInfo.serviceInfo.packageName == context.packageName }

        private const val TAG = "SupportActivity"
        private const val REQUEST_SCREEN = 1
        private const val POLL_RETRY_MS = 5_000L
        private const val PLAY_STORE = "com.android.vending"

        /** Galaxy の「ユーザー補助」→「インストール済みのサービス」。公開の資料に無い口なので、開けない機種では普通の口で開く */
        private const val SAMSUNG_INSTALLED_SERVICES = "com.samsung.accessibility.installed_service"
    }

    private lateinit var binding: ActivitySupportBinding
    private val main = Handler(Looper.getMainLooper())
    private var pairing: Account.Pairing? = null
    private var starting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySupportBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // 共有は ShareService が続けるので、戻っても止まらない。通知から開いたときは下に画面が無いので、最初の画面を開く
        binding.back.setOnClickListener {
            if (isTaskRoot) packageManager.getLaunchIntentForPackage(packageName)?.let(::startActivity)
            finish()
        }
        binding.action.setOnClickListener {
            when {
                ShareService.isSharing -> ShareService.stop(this)
                Account.isRegistered(this) -> requestScreen()
                else -> register()
            }
        }
        binding.inputSettings.setOnClickListener { explainInput() }
        binding.appInfo.setOnClickListener {
            openSettings(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
                "アプリ情報を開けません。アプリのアイコンを長押しして「アプリ情報」を押してください"
            )
        }
        // 共有中の印を通知に出すため。断っても共有はできる
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        // 「サポートを受ける」を押して開いたので、使えるなら続けて共有の許可を求める
        else if (savedInstanceState == null && Account.isRegistered(this) && !ShareService.isSharing) requestScreen()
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
            !registered -> "この携帯はまだ登録されていません。キオスクの「携帯の登録」で登録すると、そのまま使えます。登録できないときは、下のボタンでシステム管理者の承認を受けてください"
            sharing && ShareService.isWatched -> "管理者がこの画面を見ています"
            sharing -> "共有しています。管理者を待っています"
            else -> "使えます。下のボタンを押すと、この画面をシステム管理者に見せます"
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
        else "管理者の操作: まだできません。下のボタンで設定を開き、次の順に押してください\n\n${accessibilitySteps()}"
        binding.inputSettings.show(registered && !canControl)
        binding.restricted.show(registered && !canControl && mayBeRestricted())
    }

    /** OS が、ユーザー補助を初めはオンにさせない入れ方か (Android 13 から。Play から入れた物は止めない) */
    private fun mayBeRestricted() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        packageManager.getInstallSourceInfo(packageName).installingPackageName != PLAY_STORE

    /**
     * ユーザー補助の設定を開く前に、何のために使うかを見せて同意をもらう。同意するまで設定を開かない
     * (Google Play の決まりでもある。設定の画面に出る説明では代わりにならない)
     */
    private fun explainInput() {
        AlertDialog.Builder(this)
            .setTitle(R.string.input_consent_title)
            .setMessage(R.string.input_consent)
            .setPositiveButton(R.string.input_consent_agree) { _, _ -> openInputSettings() }
            .setNegativeButton(R.string.input_consent_decline, null)
            .show()
    }

    private fun openInputSettings() {
        if (isGalaxy && tryOpen(Intent(SAMSUNG_INSTALLED_SERVICES))) return
        openSettings(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
            "設定の画面を開けません。携帯の設定の「ユーザー補助」から開いてください"
        )
    }

    private val isGalaxy = Build.MANUFACTURER.equals("samsung", ignoreCase = true)

    /** 開いた設定で押す順。Galaxy は「インストール済みのサービス」から始まることも、その 1 つ手前から始まることもある */
    private fun accessibilitySteps(): String {
        val app = applicationInfo.loadLabel(packageManager)
        return listOfNotNull(
            "「インストール済みのサービス」(出ていれば)".takeIf { isGalaxy }, "「$app」", "スイッチをオン", "「許可」"
        ).mapIndexed { i, step -> "${i + 1}. $step" }.joinToString("\n")
    }

    private fun openSettings(settings: Intent, failed: String) {
        if (tryOpen(settings)) return
        ShareService.notice = failed
        render()
    }

    private fun tryOpen(settings: Intent): Boolean = try {
        startActivity(settings)
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: SecurityException) {
        // 口はあっても、ほかのアプリからは開かせない機種
        false
    }

    private fun View.show(visible: Boolean) {
        visibility = if (visible) View.VISIBLE else View.GONE
    }
}
