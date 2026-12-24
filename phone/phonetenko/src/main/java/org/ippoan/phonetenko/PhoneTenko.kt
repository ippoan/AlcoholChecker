package org.ippoan.phonetenko

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import kotlin.concurrent.thread

/** 使えない理由と、直しに行く設定の画面 (無ければ null)。 */
class PhoneTenkoProblem(val message: String, val settings: Intent?)

/**
 * 「携帯で点呼」の登録と、Bluetooth の待ち受け (ippoan/alc-app#1237・#1250)。点呼端末が出し続ける "ALCT" に
 * OS が気付くたびに起こしてもらい、[PhoneTenkoAnswer] が 8 秒答える。待ち受けは PendingIntent の scan なので、
 * 画面オフでもプロセスが終わっても OS 側に残る。
 *
 * 消えるのは再起動・アプリの更新・Bluetooth のオフ・強制停止のとき。[PhoneTenkoStarter] と
 * [PhoneTenkoJob] が始め直す (強制停止だけは、アプリを開くまで戻らない)。
 *
 * かざすほう (NFC) は [PhoneTenkoHceService]。OS が呼ぶので、始める操作は要らない。
 *
 * 特に書いていなければメインスレッドから呼ぶ。
 */
object PhoneTenko {
    private const val TAG = "PhoneTenko"
    private const val JOB_ID = 123701
    private const val JOB_INTERVAL_MS = 15 * 60 * 1000L

    /** 始め直しは OS が 30 秒に数回までに制限している。 */
    private const val RESTART_INTERVAL_MS = 10_000L
    private const val NOT_STARTED = -1

    /** Android 11 以下の scan には裏での位置の許可が要るので、Bluetooth は使わない (かざすほうだけ)。 */
    val SUPPORTS_BLUETOOTH = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    private val main = Handler(Looper.getMainLooper())

    /** このプロセスで最後に待ち受けを頼んだ結果。0 が成功、正の数は ScanCallback のエラー番号。 */
    private var scanResult = NOT_STARTED
    private var startedAt = 0L
    private var watchingBluetooth = false

    /** 登録か解除の通信中。 */
    var busy = false
        private set

    fun isRegistered(context: Context): Boolean = PhoneTenkoStore.load(context) != null

    /** 登録した会社の行き先。登録が無ければ null。 */
    fun site(context: Context): PhoneTenkoSite? = PhoneTenkoStore.load(context)?.site

    /**
     * 行き先が変わっていないかを裏で確かめ、続けてアプリの状態を会社に知らせる (画面を開いたときだけ呼ぶ)。
     * 行き先が変わっていたら、入れ替えた後に [onChange] を呼ぶ。
     */
    fun refreshSite(context: Context, appVersion: String, canControl: Boolean, onChange: () -> Unit) {
        val c = context.applicationContext
        val before = site(c) ?: return
        val status = appStatus(c, appVersion, canControl)
        thread {
            PhoneTenkoServer.refreshSite(c)
            if (site(c) != before) main.post(onChange)
            PhoneTenkoServer.report(c, status)
        }
    }

    /** 会社に知らせる状態。項目は docs/protocol-v1.md の 8.1 (無い機能・要らない許可は null) */
    private fun appStatus(c: Context, appVersion: String, canControl: Boolean): JSONObject = JSONObject()
        .put("app", appVersion)
        .put("android", Build.VERSION.RELEASE)
        .put("can_control", canControl)
        .put("notifications", c.getSystemService(NotificationManager::class.java).areNotificationsEnabled())
        .put("nfc", NfcAdapter.getDefaultAdapter(c)?.isEnabled ?: JSONObject.NULL)
        .put("nearby", if (SUPPORTS_BLUETOOTH) missingPermissions(c).isEmpty() else JSONObject.NULL)

    /** 登録した本人の携帯だと示す JSON ([json]) と、それを送ってよい会社の行き先 */
    class Proof internal constructor(val site: PhoneTenkoSite, val json: String)

    /** 連絡先とサポートの口へ送る証明。登録が無ければ null。Keystore を使うので、メインスレッドの外で呼ぶ。 */
    fun supportProof(context: Context): Proof? {
        val registration = PhoneTenkoStore.load(context) ?: return null
        val at = System.currentTimeMillis() / 1000
        val mac = PhoneTenkoProtocol.supportMac(registration.tenantId, registration.phoneId, at, registration::hmac)
        val json = JSONObject()
            .put("tenant_id", registration.tenantId).put("phone_id", registration.phoneId)
            .put("at", at).put("mac", Base64.encodeToString(mac, Base64.NO_WRAP)).toString()
        return Proof(registration.site, json)
    }

    @SuppressLint("InlinedApi")
    fun missingPermissions(context: Context): List<String> {
        if (!SUPPORTS_BLUETOOTH) return emptyList()
        return listOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT
        ).filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    /** 答えに載せる状態 (画面と電池)。どのスレッドから呼んでもよい。 */
    internal fun phoneStatus(context: Context): Byte = PhoneTenkoProtocol.status(
        context.getSystemService(PowerManager::class.java).isInteractive,
        context.getSystemService(BatteryManager::class.java)
            .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    )

    /** かざしても (NFC) 使えない理由。使えれば null。 */
    fun nfcProblem(context: Context): PhoneTenkoProblem? {
        val adapter = NfcAdapter.getDefaultAdapter(context)
        val hasHce = context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION)
        return when {
            adapter == null ->
                PhoneTenkoProblem("この携帯には NFC がありません。端末にかざして使うことはできません", null)
            !hasHce -> PhoneTenkoProblem("この機種では使えません", null)
            !adapter.isEnabled -> PhoneTenkoProblem("NFC をオンにしてください", Intent(Settings.ACTION_NFC_SETTINGS))
            // この設定は Android 10 から
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                adapter.isSecureNfcSupported && adapter.isSecureNfcEnabled -> PhoneTenkoProblem(
                "ロックしたままでは使えません。設定の「NFC の使用にロック解除が必要」をオフにしてください",
                Intent(Settings.ACTION_NFC_SETTINGS)
            )
            else -> null
        }
    }

    /** 置いても (Bluetooth) 使えない理由。使えれば null。[SUPPORTS_BLUETOOTH] のときだけ呼ぶ。 */
    fun bluetoothProblem(context: Context): PhoneTenkoProblem? {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        return when {
            // 許可へ進むボタンは、画面の側が別に出す
            missingPermissions(context).isNotEmpty() -> PhoneTenkoProblem("「付近のデバイス」の許可がありません", null)
            adapter?.isEnabled != true ->
                PhoneTenkoProblem("Bluetooth をオンにしてください", Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            !adapter.isMultipleAdvertisementSupported -> PhoneTenkoProblem("この機種では使えません", null)
            scanResult != 0 ->
                PhoneTenkoProblem("待ち受けを始められませんでした。アプリを開き直してください", null)
            else -> null
        }
    }

    /**
     * 届いた申し出の会社に登録し、待ち受けを始める。前の登録は、新しい鍵を保存できたときにだけ消える。
     * 終わったら [onResult] に、だめならその理由、成功なら null を渡す。[busy] の間に呼ばれた分は捨てる
     * (コードは 1 回しか使えないので、二重に送らない)。
     */
    fun register(context: Context, offer: PhoneTenkoOffer.Offer, onResult: (error: String?) -> Unit) {
        val c = context.applicationContext
        inBackground({ PhoneTenkoServer.claim(c, offer) }) { error ->
            if (error == null) ensure(c)
            onResult(error)
        }
    }

    /** 本人の削除。サーバーが消したと答えてから、携帯の鍵を消して待ち受けを止める。結果の返し方は [register] と同じ。 */
    fun unregister(context: Context, onResult: (error: String?) -> Unit) {
        val c = context.applicationContext
        inBackground({ PhoneTenkoServer.unregister(c) }) { error ->
            if (error == null) forget(c)
            onResult(error)
        }
    }

    private fun inBackground(work: () -> String?, done: (error: String?) -> Unit) {
        if (busy) return
        busy = true
        thread {
            val error = work()
            main.post {
                busy = false
                done(error)
            }
        }
    }

    /** 登録済みなら待ち受けを始める (始まっていれば始め直す)。何度呼んでもよい。Android 11 以下では何もしない。 */
    fun ensure(context: Context) {
        val c = context.applicationContext
        if (!SUPPORTS_BLUETOOTH || !isRegistered(c)) return
        watchBluetooth(c)
        scheduleJob(c)
        val now = SystemClock.elapsedRealtime()
        if (scanResult != NOT_STARTED && now - startedAt < RESTART_INTERVAL_MS) return
        scanResult = startScan(c)
        startedAt = now
        Log.i(TAG, "待ち受け${if (scanResult == 0) "開始" else "失敗 error=$scanResult"}")
    }

    /** このプロセスで始めた待ち受けが残っているなら何もしない [ensure]。 */
    internal fun ensureStarted(context: Context) {
        if (scanResult != 0) ensure(context)
    }

    /** OS から、待ち受けが止まったと知らされた。 */
    internal fun onScanError(errorCode: Int) {
        Log.w(TAG, "待ち受けが止まった error=$errorCode")
        scanResult = errorCode
    }

    // 結果を OS が intent に入れるので MUTABLE が要る
    @SuppressLint("InlinedApi")
    private fun pendingIntent(c: Context): PendingIntent = PendingIntent.getBroadcast(
        c, 0, Intent(c, PhoneTenkoAnswer::class.java).addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
    )

    private fun scanner(c: Context): BluetoothLeScanner? =
        c.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner

    @SuppressLint("MissingPermission")
    private fun startScan(c: Context): Int {
        if (missingPermissions(c).isNotEmpty()) return NOT_STARTED
        val scanner = scanner(c) ?: return NOT_STARTED
        val magic = PhoneTenkoProtocol.CALL_MAGIC
        val anyValue = ByteArray(PhoneTenkoProtocol.VALUE_LENGTH)
        val filter = ScanFilter.Builder()
            .setManufacturerData(
                BleAdvertise.COMPANY_ID, magic + anyValue, ByteArray(magic.size) { 0xFF.toByte() } + anyValue
            )
            .build()
        // 実機の画面オフで、気付く間隔の中央値 10.7 秒・最大 32 秒だった設定。変えるときは測り直す
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        return try {
            scanner.stopScan(pendingIntent(c)) // 前の待ち受けが OS 側に残っていれば外す
            scanner.startScan(listOf(filter), settings, pendingIntent(c))
        } catch (e: RuntimeException) { // 権限なし・Bluetooth がオフ
            Log.w(TAG, "待ち受けを始められない (${e.javaClass.simpleName})")
            NOT_STARTED
        }
    }

    /**
     * Bluetooth のオン・オフは manifest では受けられないので、プロセスが生きている間だけ見張る。
     * 生きていなければ [PhoneTenkoStarter] か [PhoneTenkoJob] が始め直す。
     */
    private fun watchBluetooth(c: Context) {
        if (watchingBluetooth) return
        watchingBluetooth = true
        // OS だけが送れる protected broadcast なので、exported の指定は要らない
        c.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                    BluetoothAdapter.STATE_OFF -> scanResult = NOT_STARTED
                    BluetoothAdapter.STATE_ON -> {
                        scanResult = NOT_STARTED // オフで消えているので、間隔を待たずに始める
                        ensure(c)
                    }
                }
            }
        }, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
    }

    private fun scheduleJob(c: Context) {
        val scheduler = c.getSystemService(JobScheduler::class.java) ?: return
        if (scheduler.getPendingJob(JOB_ID) != null) return
        val ok = scheduler.schedule(
            JobInfo.Builder(JOB_ID, ComponentName(c, PhoneTenkoJob::class.java))
                .setPeriodic(JOB_INTERVAL_MS)
                .setPersisted(true)
                .build()
        ) == JobScheduler.RESULT_SUCCESS
        Log.i(TAG, "始め直しのジョブを予約: $ok")
    }

    @SuppressLint("MissingPermission")
    private fun forget(c: Context) {
        PhoneTenkoStore.clear(c)
        c.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
        try {
            scanner(c)?.stopScan(pendingIntent(c))
        } catch (e: RuntimeException) {
            // 権限が無い・Bluetooth がオフなら、待ち受けも無い
        }
        scanResult = NOT_STARTED
        PhoneTenkoAnswer.stop()
        Log.i(TAG, "登録を消して待ち受けを止めた")
    }
}
