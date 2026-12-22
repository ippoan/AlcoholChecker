package org.ippoan.employee

import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.TextView
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import org.ippoan.employee.databinding.ActivityMainBinding
import org.ippoan.phonetenko.PhoneTenko
import org.ippoan.phonetenko.PhoneTenkoProblem
import org.ippoan.phonetenko.PhoneTenkoQr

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
        binding.scan.setOnClickListener { scan() }
        binding.unregister.setOnClickListener {
            confirm("この携帯の登録を消しますか", "消すと、この携帯では点呼できなくなります", "消す") {
                Registration.unregister(this)
            }
        }
        // 作り直しと、履歴から開いたときは、前に使ったコードが残っている
        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !fromHistory) receive(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    override fun onStart() {
        super.onStart()
        Registration.onChange = ::render
        // OS だけが送れる protected broadcast なので、exported の指定は要らない
        registerReceiver(adapterChanged, IntentFilter(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED).apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        })
    }

    override fun onResume() {
        super.onResume()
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
    }

    /** 携帯のカメラで QR を読んで開かれた。 */
    private fun receive(intent: Intent) {
        intent.data?.let { onQr(it.toString()) }
    }

    private fun scan() {
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(this, options).startScan()
            .addOnSuccessListener { onQr(it.rawValue) }
            .addOnFailureListener {
                Log.w(TAG, "QR の読み取りを始められない (${it.javaClass.simpleName})")
                notice("QR を読む画面を開けませんでした。しばらくしてからもう一度お試しください")
            }
    }

    private fun onQr(text: String?) {
        if (PhoneTenko.busy) return
        val code = PhoneTenkoQr.parseCode(text)
        when {
            code == null -> notice("登録の QR ではありません。管理者の QR を読んでください")
            !PhoneTenko.isRegistered(this) -> Registration.register(this, code)
            // 1 台に 1 社だけ。コードは 1 回しか使えないので、送る前に確かめる
            else -> confirm("いまの登録を消して入れ替えますか", "この携帯は登録済みです", "入れ替える") {
                Registration.register(this, code)
            }
        }
    }

    private fun notice(message: String) {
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

    private fun refresh() {
        PhoneTenko.ensure(this)
        render()
    }

    private fun render() {
        val busy = PhoneTenko.busy
        val registered = PhoneTenko.isRegistered(this)
        binding.progress.show(busy)
        binding.guide.show(!busy && !registered)
        binding.scan.show(!busy && !registered)
        binding.card.show(!busy && registered)
        binding.unregister.show(!busy && registered)
        binding.notice.show(!busy && Registration.notice != null)
        binding.notice.text = Registration.notice

        // 名前と会社は、サーバーの応答に足されてから出す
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

        if (Registration.askPermissions) {
            Registration.askPermissions = false
            val missing = PhoneTenko.missingPermissions(this)
            if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 0)
        }
    }

    private fun renderWay(text: TextView, fix: Button, name: String, problem: PhoneTenkoProblem?, ready: String) {
        text.text = "$name: ${problem?.message ?: ready}"
        val settings = problem?.settings
        fix.show(settings != null)
        fix.setOnClickListener {
            try {
                startActivity(settings)
            } catch (e: ActivityNotFoundException) {
                notice("設定の画面を開けません。携帯の設定から直してください")
            }
        }
    }

    private fun View.show(visible: Boolean) {
        visibility = if (visible) View.VISIBLE else View.GONE
    }

    private companion object {
        const val TAG = "MainActivity"
    }
}
