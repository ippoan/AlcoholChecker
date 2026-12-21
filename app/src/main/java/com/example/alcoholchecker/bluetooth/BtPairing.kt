package com.example.alcoholchecker.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject

/** ページへ `bt-pair-result` として返す状態 (ippoan/alc-app#1228)。始まりが BONDING、残りは終わり。 */
enum class BtPairState(val wire: String, val message: String) {
    BONDING("bonding", "ペアリングしています。パソコンとスマホの両方で確認を押してください"),
    BONDED("bonded", "ペアリングできました"),
    FAILED("failed", "ペアリングできませんでした。もう一度お試しください"),
    NO_BLUETOOTH("no_bluetooth", "スマホの Bluetooth をオンにしてください"),
    NO_PERMISSION("no_permission", "Bluetooth を使う許可がありません。「付近のデバイス」を許可してください");

    /** ページに CustomEvent を流すスクリプト。detail は JSON で組む。 */
    fun toScript(): String {
        val detail = JSONObject()
            .put("ok", this == BONDED)
            .put("state", wire)
            .put("message", message)
        return "window.dispatchEvent(new CustomEvent('bt-pair-result', { detail: $detail }))"
    }
}

/**
 * アドレスを指定した Bluetooth のペアリング。すべてメインスレッドから呼ぶ。
 * BLUETOOTH_CONNECT の許可は呼び出し側で済ませておく。
 */
@SuppressLint("MissingPermission")
class BtPairing(
    private val context: Context,
    private val onState: (BtPairState) -> Unit
) {
    companion object {
        private const val TAG = "BtPairing"
        private const val TIMEOUT_MS = 60_000L
        private val ADDRESS = Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$")

        /** 大文字にそろえたアドレス。形が外れていれば null。 */
        fun normalizeAddress(raw: String?): String? =
            raw?.uppercase()?.takeIf { ADDRESS.matches(it) }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val timeout = Runnable {
        Log.w(TAG, "Pairing timed out")
        finish(BtPairState.FAILED)
    }
    private var receiver: BroadcastReceiver? = null

    /** @param address [normalizeAddress] を通したもの */
    fun start(address: String) {
        cancel()
        val adapter =
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            finish(BtPairState.NO_BLUETOOTH)
            return
        }
        try {
            pair(adapter, adapter.getRemoteDevice(address))
        } catch (e: SecurityException) {
            Log.w(TAG, "Pairing not permitted", e)
            finish(BtPairState.FAILED)
        }
    }

    /** 監視をやめる。結果は流さない (呼び直し・Activity の終了用)。 */
    fun cancel() {
        handler.removeCallbacks(timeout)
        receiver?.let { context.unregisterReceiver(it) }
        receiver = null
    }

    private fun pair(adapter: BluetoothAdapter, device: BluetoothDevice) {
        // 状態を読んだ後の変化を取りこぼさないよう、先に受信を始める
        watch(device.address)
        when (device.bondState) {
            BluetoothDevice.BOND_BONDED -> {
                finishBonded(device.address)
                return
            }
            // 前の呼び出しのペアリングが OS 側で続いている。createBond は打ち直さず結果を待つ
            BluetoothDevice.BOND_BONDING -> Unit
            else -> {
                stopDiscovery(adapter)
                if (!device.createBond()) {
                    finish(BtPairState.FAILED)
                    return
                }
            }
        }
        handler.postDelayed(timeout, TIMEOUT_MS)
        onState(BtPairState.BONDING)
    }

    private fun watch(address: String) {
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                // 片付けた後に届いた分は捨てる
                if (receiver !== this) return
                @Suppress("DEPRECATION")
                val device =
                    intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                if (device?.address != address) return
                when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
                    BluetoothDevice.BOND_BONDED -> finishBonded(address)
                    BluetoothDevice.BOND_NONE -> finish(BtPairState.FAILED)
                }
            }
        }
        // OS だけが送れる protected broadcast なので exported の指定は要らない。
        // NOT_EXPORTED にすると、送り主が system でなく bluetooth の uid なので届かないおそれがある
        context.registerReceiver(r, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
        receiver = r
    }

    /** 走査中はペアリングが失敗しやすい。BLUETOOTH_SCAN が無ければ止められないが、そのまま続ける。 */
    private fun stopDiscovery(adapter: BluetoothAdapter) {
        try {
            adapter.cancelDiscovery()
        } catch (e: SecurityException) {
            Log.w(TAG, "cancelDiscovery not permitted: ${e.message}")
        }
    }

    private fun finishBonded(address: String) {
        // 以後、この PC がつないできたら PresenceBeacon が応える
        PresenceStore.registerPc(context, address)
        finish(BtPairState.BONDED)
    }

    private fun finish(state: BtPairState) {
        cancel()
        onState(state)
    }
}
