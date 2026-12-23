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
import android.view.View
import android.widget.Button
import android.widget.TextView
import org.ippoan.employee.databinding.ActivityMainBinding
import org.ippoan.phonetenko.PhoneTenko
import org.ippoan.phonetenko.PhoneTenkoProblem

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
            confirm("この携帯の登録を消しますか", "消すと、この携帯では点呼できなくなります", "消す") {
                Registration.unregister(this)
            }
        }
        IssuanceRegistry.register(this) { Registration.onChange?.invoke() }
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
        IssuanceRegistry.failed?.let {
            binding.guide.text = getString(R.string.guide_unavailable, it)
        } ?: binding.guide.setText(R.string.guide)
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
}
