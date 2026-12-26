package org.ippoan.employee

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import com.google.android.gms.common.moduleinstall.InstallStatusListener
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate.InstallState
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import org.ippoan.employee.databinding.ActivityMainBinding
import org.ippoan.phonetenko.PhoneTenko
import org.ippoan.phonetenko.PhoneTenkoProblem
import org.ippoan.support.SupportActivity
import kotlin.concurrent.thread

/** 社員証の画面 1 つだけ。点呼はこの画面を開かずに、携帯をかざすか置くだけでできる。 */
class MainActivity : Activity() {
    private lateinit var binding: ActivityMainBinding

    /** NFC・Bluetooth のオン・オフが変わった。 */
    private val adapterChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.unregister.setOnClickListener {
            confirm("この携帯の登録を消しますか", "消すと、この携帯を社員証の代わりに使えなくなります", "消す") {
                Registration.unregister(this)
            }
        }
        binding.scan.setOnClickListener { scan() }
        binding.contacts.setOnClickListener { startActivity(Intent(this, ContactsActivity::class.java)) }
        binding.callerChange.setOnClickListener {
            openSettings(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        }
        binding.support.setOnClickListener { startActivity(Intent(this, SupportActivity::class.java)) }
        binding.permissionFix.setOnClickListener { askPermissions(PERMISSION_BUTTON) }
        IssuanceRegistry.register(this) { Registration.onChange?.invoke() }
        // これから登録する携帯では、ボタンを押す前に読み取りの部品を入れ始めておく
        if (PhoneTenko.site(this) == null) {
            moduleInstall.installModules(ModuleInstallRequest.newBuilder().addApi(scanner).build())
                .addOnFailureListener { Log.w(TAG, "読み取りの部品を先に入れられない", it) }
        }
    }

    override fun onDestroy() {
        stopWaitingForScanner()
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        Registration.onChange = ::render
        PhoneTenko.refreshSite(this, versionName(), SupportActivity.isInputAllowed(this)) { Registration.onChange?.invoke() }
        Registration.loadOwner(this)
        // OS だけが送れる protected broadcast なので、exported の指定は要らない
        registerReceiver(adapterChanged, IntentFilter(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED).apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        })
    }

    /** この画面が一番前か。登録の間は、Google の画面が上に重なっていても onStop が来ず、[render] は呼ばれる */
    private var inFront = false

    override fun onPause() {
        inFront = false
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        inFront = true
        refresh() // 設定を直して戻ったときもここで始まる
    }

    override fun onStop() {
        unregisterReceiver(adapterChanged)
        Registration.onChange = null
        super.onStop()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
        // 2 回断った後は、OS が確認の窓を出さずに断りを返す。ボタンから来たときは設定の画面へ進む
        if (requestCode == PERMISSION_BUTTON && !couldExplain && !canExplain() &&
            PhoneTenko.missingPermissions(this).isNotEmpty()
        ) openAppSettings()
    }

    /** 求める前に、OS が「1 回だけ断られている」と見ていたか (このときは確認の窓がもう一度出る)。 */
    private var couldExplain = false

    private fun canExplain() =
        PhoneTenko.missingPermissions(this).any { shouldShowRequestPermissionRationale(it) }

    private fun askPermissions(requestCode: Int) {
        val missing = PhoneTenko.missingPermissions(this)
        if (missing.isEmpty()) return
        couldExplain = canExplain()
        requestPermissions(missing.toTypedArray(), requestCode)
    }

    /** このアプリの情報の画面 (許可の画面そのものを開く口は、普通のアプリには無い)。 */
    private fun openAppSettings() {
        Toast.makeText(this, R.string.permission_steps, Toast.LENGTH_LONG).show()
        openSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    private fun openSettings(settings: Intent) {
        try {
            startActivity(settings)
        } catch (e: ActivityNotFoundException) {
            notice("設定の画面を開けません。携帯の設定から直してください")
        }
    }

    private val scanner by lazy {
        GmsBarcodeScanning.getClient(
            this, GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        )
    }
    private val moduleInstall by lazy { ModuleInstall.getClient(this) }

    /** 読み取りの部品が入るのを待っている間だけある。 */
    private var scannerWait: InstallStatusListener? = null

    private fun stopWaitingForScanner() {
        scannerWait?.let { moduleInstall.unregisterListener(it) }
        scannerWait = null
    }

    /**
     * 読み取りの部品は Google Play 開発者サービスが後から入れるので、初めての携帯にはまだ無いことがある。
     * 無いまま開くと失敗するので、入るのを待ってから開く。待っている間にもう一度押されたら、頼み直す。
     */
    private fun scan() {
        stopWaitingForScanner()
        val wait = object : InstallStatusListener {
            override fun onInstallStatusUpdated(update: ModuleInstallStatusUpdate) {
                if (scannerWait !== this) return
                when (update.installState) {
                    InstallState.STATE_COMPLETED -> {
                        stopWaitingForScanner()
                        // ほかの画面を見ている間に、急にカメラを開かない
                        if (inFront) startScan() else notice("カメラの準備ができました。「登録用カメラ起動」を押してください")
                    }
                    InstallState.STATE_FAILED, InstallState.STATE_CANCELED -> {
                        stopWaitingForScanner()
                        Log.w(TAG, "読み取りの部品が入らない (state=${update.installState} error=${update.errorCode})")
                        notice("カメラの準備ができませんでした。通信を確かめて、もう一度押すか、携帯のカメラのアプリで QR を読んでください")
                    }
                }
            }
        }
        scannerWait = wait
        moduleInstall.installModules(ModuleInstallRequest.newBuilder().addApi(scanner).setListener(wait).build())
            .addOnSuccessListener {
                if (scannerWait !== wait) return@addOnSuccessListener
                if (it.areModulesAlreadyInstalled()) {
                    stopWaitingForScanner()
                    startScan()
                } else {
                    notice("カメラを準備しています。終わると自動で開きます。進まないときは、通信を確かめて、もう一度押してください")
                }
            }
            .addOnFailureListener {
                if (scannerWait !== wait) return@addOnFailureListener
                stopWaitingForScanner()
                Log.w(TAG, "読み取りの部品を確かめられない", it)
                startScan() // 確かめられないだけで、部品はあるかもしれない
            }
    }

    /**
     * キオスクの Chrome が出した QR を読み、Google Play 開発者サービスの登録の画面へ渡す (携帯のカメラで読むのと同じ)。
     * 近くにあるかの確認と、アプリを選ぶ画面はその先で出る。
     */
    private fun startScan() {
        notice(null)
        scanner.startScan()
            .addOnSuccessListener { open(it.rawValue.orEmpty()) }
            .addOnFailureListener {
                val code = (it as? MlKitException)?.errorCode
                Log.w(TAG, "カメラを開けない (code=$code)", it)
                notice("カメラを開けませんでした。携帯のカメラのアプリで QR を読んでください")
            }
    }

    private fun open(qr: String) {
        // Chrome が別の端末とつなぐときの QR だけを開く (ほかの URL は開かない)
        if (!qr.startsWith("FIDO:/")) return notice("登録の QR ではありません。キオスクの「携帯の登録」で出る QR を読んでください")
        try {
            // 登録の画面を、このアプリの画面の上に重ねない (このアプリに戻ったときに閉じられないように)
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(qr)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            notice("この携帯では登録の画面を開けません。Google Play 開発者サービスを更新してください")
        }
    }

    private fun notice(message: String?) {
        Registration.notice = message
        render()
    }

    private fun confirm(title: String, message: String, action: String, onConfirm: () -> Unit) {
        if (isFinishing) return
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(action) { _, _ -> onConfirm() }
            .setNegativeButton("やめる", null)
            .show()
    }

    private fun versionName(): String = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()

    private fun refresh() {
        PhoneTenko.ensure(this)
        render()
    }

    private fun render() {
        val busy = PhoneTenko.busy
        val site = PhoneTenko.site(this)
        val registered = site != null
        binding.progress.show(busy)
        binding.permission.show(registered && PhoneTenko.missingPermissions(this).isNotEmpty())
        binding.version.text = getString(R.string.version, versionName())
        binding.guide.show(!busy && !registered)
        binding.scan.isEnabled = !busy && IssuanceRegistry.failed == null
        IssuanceRegistry.failed?.let {
            binding.guide.text = getString(R.string.guide_unavailable, it)
        } ?: binding.guide.setText(R.string.guide)
        binding.card.show(!busy && registered)
        binding.contacts.show(!busy && site?.contacts != null)
        // 登録の無い携帯は、一歩庵のサポートの承認を受ける
        binding.support.show(site == null || site.support != null)
        binding.unregister.show(!busy && registered)
        binding.notice.show(!busy && Registration.notice != null)
        binding.notice.text = Registration.notice

        binding.owner.show(Registration.ownerName != null)
        binding.owner.text = Registration.ownerName
        binding.model.text = Build.MODEL
        val showsBluetooth = PhoneTenko.SUPPORTS_BLUETOOTH
        binding.bluetooth.show(showsBluetooth)
        binding.bluetoothFix.show(false)
        renderWay(
            binding.nfc, binding.nfcFix, "かざす", PhoneTenko.nfcProblem(this),
            // Android 11 以下は、画面が消えていると NFC で答えられない
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) "画面を消したままかざせます" else "画面をつけてかざしてください"
        )
        if (showsBluetooth) {
            renderWay(
                binding.bluetooth, binding.bluetoothFix, "置く", PhoneTenko.bluetoothProblem(this),
                "画面を消したまま置けます"
            )
        }

        renderCallerName(site == null || site.contacts != null)

        // 前に出るまで待つ。登録の直後に求めると、Google の画面が結果を PC へ返す前に裏へ回って止まり、PC が完了にならない
        // (2026-12-24)。Google の画面が閉じれば onResume から来る
        if (Registration.askPermissions && inFront) {
            Registration.askPermissions = false
            askPermissions(PERMISSION_AFTER_REGISTER)
        }
    }

    /** 着信のときに社員の名前を出す設定。使えるまでは社員証の欄の「使う」、使えたら行の横の歯車 (やめるとき) */
    private fun renderCallerName(hasContacts: Boolean) {
        val available = hasContacts && CallerNameService.isAvailable(this)
        val chosen = CallerNameService.isChosen(this)
        val notifies = CallerNameService.canNotify(this)
        val overlays = CallerBand.isAllowed(this)
        binding.caller.show(available)
        binding.callerFix.show(available && !(chosen && notifies && overlays))
        binding.callerChange.show(available && chosen)
        if (!available) return
        binding.caller.setText(
            when {
                !chosen -> R.string.caller_off
                !notifies -> R.string.caller_no_notification
                !overlays -> R.string.caller_no_overlay
                else -> R.string.caller_on
            }
        )
        binding.callerFix.setOnClickListener {
            when {
                !chosen -> askCallerName()
                !notifies -> openSettings(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                )
                else -> openSettings(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.fromParts("package", packageName, null))
                )
            }
        }
    }

    private fun askCallerName() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startActivityForResult(CallerNameService.askIntent(this), REQUEST_CALLER)
        }
    }

    /** 名前は通知で出すので、選んでもらった後に通知の許可も求める。名前と番号の控えも、このとき作っておく */
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CALLER || resultCode != RESULT_OK) return
        thread { runCatching { Contacts.sync(applicationContext) } }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !CallerNameService.canNotify(this)) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), PERMISSION_NOTIFICATION)
        }
    }

    private fun renderWay(text: TextView, fix: Button, name: String, problem: PhoneTenkoProblem?, ready: String) {
        text.text = "$name: ${problem?.message ?: ready}"
        val settings = problem?.settings
        fix.show(settings != null)
        fix.setOnClickListener { settings?.let(::openSettings) }
    }

    private fun View.show(visible: Boolean) {
        visibility = if (visible) View.VISIBLE else View.GONE
    }

    private companion object {
        const val TAG = "MainActivity"
        const val PERMISSION_AFTER_REGISTER = 0
        const val PERMISSION_BUTTON = 1
        const val PERMISSION_NOTIFICATION = 2
        const val REQUEST_CALLER = 1
    }
}
