package com.example.alcoholchecker.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * 「携帯で点呼」の待ち受け (ippoan/alc-app#1237)。点呼端末が出し続ける "ALCT" に OS が気付くたびに
 * 起こしてもらい、[PhoneTenkoAnswer] が 8 秒答える。待ち受けは PendingIntent の scan なので、
 * 画面オフでもプロセスが終わっても OS 側に残る。
 *
 * 消えるのは再起動・アプリの更新・Bluetooth のオフ・強制停止のとき。[PhoneTenkoStarter] と
 * [PhoneTenkoJob] が、常駐の WatchdogService に頼らずに始め直す (強制停止だけは、アプリを開くまで戻らない)。
 *
 * [getState] のほかはメインスレッドから呼ぶ。
 */
object PhoneTenko {
    private const val TAG = "PhoneTenko"
    private const val UNREGISTER_URL = "https://alc.ippoan.org/api/employee-phones/unregister"
    private const val KEY_LENGTH = 32
    private const val JOB_ID = 123701
    private const val JOB_INTERVAL_MS = 15 * 60 * 1000L

    /** 始め直しは OS が 30 秒に数回までに制限している。 */
    private const val RESTART_INTERVAL_MS = 10_000L
    private const val NOT_STARTED = -1
    private const val STALE_MS = 3_000L

    const val WRONG_PAGE = "この画面では「携帯で点呼」を使えません"
    private const val NO_KIOSK = "この端末では「携帯で点呼」を使えません"
    private const val OLD_ANDROID = "「携帯で点呼」には Android 12 以上が必要です"
    private val UUID_FORMAT = Regex("^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$")

    private val main = Handler(Looper.getMainLooper())

    /** このプロセスで最後に待ち受けを頼んだ結果。0 が成功、正の数は ScanCallback のエラー番号。 */
    @Volatile
    private var scanResult = NOT_STARTED
    private var startedAt = 0L
    private var watchingBluetooth = false
    private var unregistering = false

    /** 使えない携帯ならその理由。 */
    private fun unavailable(context: Context): String? = when {
        // キオスク端末は呼ぶ側で、本人の携帯ではない
        context.getSystemService(DevicePolicyManager::class.java)
            ?.isDeviceOwnerApp(context.packageName) == true -> NO_KIOSK
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S -> OLD_ANDROID
        else -> null
    }

    fun isRegistered(context: Context): Boolean =
        unavailable(context) == null && PhoneTenkoStore.load(context) != null

    fun missingPermissions(context: Context): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return emptyList()
        return listOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT
        ).filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
    }

    /** 登録済みの携帯が、いま待ち受けていない理由。待ち受けていれば null。 */
    fun problem(context: Context): String? = blocker(context)
        ?: if (scanResult != 0) "待ち受けを始められませんでした。アプリを開き直してください" else null

    /** チップに触れても答えられない理由。すぐ消える文で出すので、許可の案内は短くする。 */
    internal fun touchProblem(context: Context): String? = unavailable(context) ?: when {
        PhoneTenkoStore.load(context) == null -> "この携帯は登録されていません"
        missingPermissions(context).isNotEmpty() -> "Bluetooth の許可がありません。アプリを開いて許可してください"
        else -> blocker(context)
    }

    /** 携帯の設定や機種のせいで、待ち受けも答えもできない理由。 */
    private fun blocker(context: Context): String? {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        return when {
            missingPermissions(context).isNotEmpty() ->
                "Bluetooth を使う許可がありません。スマホの設定で、このアプリに「付近のデバイス」を許可してください"
            adapter?.isEnabled != true -> "スマホの Bluetooth をオンにしてください"
            !adapter.isMultipleAdvertisementSupported -> "この機種では「携帯で点呼」を使えません"
            else -> null
        }
    }

    /** ページへ返す JSON: { registered, listening, message }。どのスレッドから呼んでもよい。 */
    fun getState(context: Context): String {
        val registered = isRegistered(context)
        val message = unavailable(context) ?: if (registered) problem(context) else null
        return stateJson(registered, registered && message == null, message)
    }

    fun stateJson(registered: Boolean, listening: Boolean, message: String?): String = JSONObject()
        .put("registered", registered)
        .put("listening", listening)
        .put("message", message ?: JSONObject.NULL)
        .toString()

    /** 鍵を取り込む。だめならその理由を返す。待ち受けは、許可をもらってから [ensure] で始める。 */
    fun register(context: Context, tenantId: String?, phoneId: String?, keyBase64: String?): String? {
        unavailable(context)?.let { return it }
        val tenant = tenantId?.lowercase()
        val phone = phoneId?.lowercase()
        val key = try {
            Base64.decode(keyBase64.orEmpty(), Base64.DEFAULT)
        } catch (e: IllegalArgumentException) {
            null
        }
        if (tenant == null || !UUID_FORMAT.matches(tenant) ||
            phone == null || !UUID_FORMAT.matches(phone) || key?.size != KEY_LENGTH
        ) {
            Log.w(TAG, "登録の中身の形が違う")
            return "登録できませんでした。管理者に QR を出し直してもらってください"
        }
        return try {
            PhoneTenkoStore.save(context, tenant, phone, key)
            null
        } catch (e: Exception) {
            Log.w(TAG, "鍵を保存できない (${e.javaClass.simpleName})")
            "登録をスマホに保存できませんでした。管理者に QR を出し直してもらってください"
        } finally {
            key.fill(0)
        }
    }

    /** 登録済みなら待ち受けを始める (始まっていれば始め直す)。何度呼んでもよい。 */
    fun ensure(context: Context) {
        val c = context.applicationContext
        if (!isRegistered(c)) return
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

    /** 点呼端末の呼びだけを通す filter。 */
    internal fun callFilter(): ScanFilter {
        val magic = PhoneTenkoProtocol.CALL_MAGIC
        val anyValue = ByteArray(PhoneTenkoProtocol.VALUE_LENGTH)
        return ScanFilter.Builder()
            .setManufacturerData(
                BleAdvertise.COMPANY_ID, magic + anyValue, ByteArray(magic.size) { 0xFF.toByte() } + anyValue
            )
            .build()
    }

    /**
     * 聞いた呼びの値。呼びでなければ null。配信は溜まることがあるので、端末が止めた後まで
     * 答え続けないよう、古いものも null にする。
     */
    internal fun heardValue(result: ScanResult): ByteArray? {
        val value = PhoneTenkoProtocol.parseCall(
            result.scanRecord?.getManufacturerSpecificData(BleAdvertise.COMPANY_ID)
        )
        val age = SystemClock.elapsedRealtime() - result.timestampNanos / 1_000_000
        return if (age > STALE_MS) null else value
    }

    @SuppressLint("MissingPermission")
    private fun startScan(c: Context): Int {
        if (missingPermissions(c).isNotEmpty()) return NOT_STARTED
        val scanner = scanner(c) ?: return NOT_STARTED
        // 実機の画面オフで、気付く間隔の中央値 10.7 秒・最大 32 秒だった設定。変えるときは測り直す
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        return try {
            scanner.stopScan(pendingIntent(c)) // 前の待ち受けが OS 側に残っていれば外す
            BleScanBudget.shared.record(SystemClock.elapsedRealtime())
            scanner.startScan(listOf(callFilter()), settings, pendingIntent(c))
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
        // OS だけが送れる protected broadcast。exported の指定をしない理由は BtPairing と同じ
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

    /**
     * 本人の削除。サーバーが消したと答えてから、携帯の鍵を消して待ち受けを止める。
     * [onResult] はメインスレッドで呼ぶ。続けて押された分は捨てる (結果は 1 回だけ返る)。
     */
    fun unregister(context: Context, onResult: (ok: Boolean, message: String) -> Unit) {
        if (unregistering) return
        val c = context.applicationContext
        val registration = if (isRegistered(c)) PhoneTenkoStore.load(c) else null
        if (registration == null) {
            onResult(false, "この携帯は登録されていません")
            return
        }
        unregistering = true
        thread {
            val error = requestUnregister(registration)
            main.post {
                unregistering = false
                // 待っている間に登録し直されていたら、新しい登録は残す
                if (error == null && PhoneTenkoStore.load(c)?.phoneId == registration.phoneId) forget(c)
                onResult(error == null, error ?: "この携帯の登録を消しました")
            }
        }
    }

    /** サーバーが消したら null、だめならその理由。 */
    private fun requestUnregister(registration: PhoneTenkoRegistration): String? {
        try {
            val mac = PhoneTenkoProtocol.unregisterMac(
                registration.tenantId, registration.phoneId, registration::hmac
            )
            val body = JSONObject()
                .put("tenant_id", registration.tenantId)
                .put("phone_id", registration.phoneId)
                .put("mac", Base64.encodeToString(mac, Base64.NO_WRAP))
            val connection = URL(UNREGISTER_URL).openConnection() as HttpURLConnection
            val status = try {
                connection.requestMethod = "POST"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 10_000
                connection.readTimeout = 10_000
                connection.setRequestProperty("Content-Type", "application/json")
                connection.doOutput = true
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                connection.responseCode
            } finally {
                connection.disconnect()
            }
            Log.i(TAG, "登録の削除: HTTP $status")
            // 204 だけを成功とみる。口が無いときに画面の HTML が 200 で返っても、鍵を消さない
            if (status == HttpURLConnection.HTTP_NO_CONTENT) return null
            return "登録を消せませんでした。あとでもう一度お試しください。続くときは管理者に消してもらってください"
        } catch (e: IOException) {
            Log.w(TAG, "登録の削除で通信できない (${e.javaClass.simpleName})")
            return "通信できませんでした。あとでもう一度お試しください"
        } catch (e: Exception) { // Keystore の失敗
            Log.w(TAG, "登録の削除の署名ができない (${e.javaClass.simpleName})")
            return "登録を消せませんでした。管理者に消してもらってください"
        }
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

/** 気付きの配信の宛先。気付くたびに 8 秒答える。受信も広告の callback もメインスレッドで動く。 */
class PhoneTenkoAnswer : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val c = context.applicationContext
        val error = intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, 0)
        if (error != 0) {
            PhoneTenko.onScanError(error)
            return
        }
        @Suppress("DEPRECATION")
        val latest = intent
            .getParcelableArrayListExtra<ScanResult>(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT)
            ?.maxByOrNull { it.timestampNanos } ?: return
        val value = PhoneTenko.heardValue(latest) ?: return
        if (!PhoneTenkoRules.answersCall(SystemClock.elapsedRealtime(), last)) return
        if (!PhoneTenko.isRegistered(c)) return
        val registration = PhoneTenkoStore.load(c) ?: return
        val pending = goAsync()
        answer(c, registration, value) { pending.finish() }
    }

    companion object {
        private const val TAG = "PhoneTenkoAnswer"
        private const val ANSWER_MS = 8_000
        private const val START_WAIT_MS = 1_500L
        private val main = Handler(Looper.getMainLooper())
        private var advertiser: BluetoothLeAdvertiser? = null
        private var callback: AdvertiseCallback? = null
        private var last: PhoneTenkoRules.Answer? = null

        /** チップに触れて聞いた呼びに、すぐ答える。[onDone] は 1 回だけ呼ぶ。 */
        internal fun answerTouch(c: Context, value: ByteArray, touchedAt: Long, onDone: (started: Boolean) -> Unit) {
            val registration = if (PhoneTenko.isRegistered(c)) PhoneTenkoStore.load(c) else null
            when {
                registration == null -> onDone(false)
                PhoneTenkoRules.answersTouch(SystemClock.elapsedRealtime(), touchedAt, value, last) ->
                    answer(c, registration, value, onDone)
                else -> onDone(true) // 触れた後に、待ち受けの方が答えた
            }
        }

        /** 8 秒答える。前の答えが残っていれば止めて出し直す。[onDone] は 1 回だけ呼ぶ。 */
        private fun answer(
            c: Context,
            registration: PhoneTenkoRegistration,
            value: ByteArray,
            onDone: (started: Boolean) -> Unit
        ) {
            var finished = false
            fun finish(started: Boolean) {
                if (finished) return
                finished = true
                onDone(started)
            }

            val screenOn = c.getSystemService(PowerManager::class.java).isInteractive
            val battery = c.getSystemService(BatteryManager::class.java)
                .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val payload = try {
                PhoneTenkoProtocol.answer(
                    value,
                    PhoneTenkoProtocol.status(screenOn, battery),
                    ByteArray(PhoneTenkoProtocol.NONCE_LENGTH).also { SecureRandom().nextBytes(it) },
                    registration::hmac
                )
            } catch (e: Exception) { // Keystore の失敗
                Log.w(TAG, "署名できない (${e.javaClass.simpleName})")
                finish(false)
                return
            }

            val cb = object : AdvertiseCallback() {
                override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                    Log.i(TAG, "答え開始 screen=${if (screenOn) "on" else "off"}")
                    finish(true)
                }

                override fun onStartFailure(errorCode: Int) {
                    Log.w(TAG, "答え失敗 error=$errorCode")
                    if (callback === this) last = null
                    finish(false)
                }
            }
            stop() // 残っている前の答え
            // 止めるのは OS。この後プロセスが凍っても 8 秒で終わる
            advertiser = BleAdvertise.start(c, TAG, payload, ANSWER_MS, cb)
            if (advertiser == null) {
                finish(false)
                return
            }
            callback = cb
            val now = SystemClock.elapsedRealtime()
            last = PhoneTenkoRules.Answer(value, now, now + ANSWER_MS)
            // 広告が始まるまでは寝かせない。終わりまでは待たない (次の配信が詰まるため)
            main.postDelayed({ finish(false) }, START_WAIT_MS)
        }

        /** 出している答えを止める。 */
        @SuppressLint("MissingPermission")
        internal fun stop() {
            try {
                callback?.let { advertiser?.stopAdvertising(it) }
            } catch (e: RuntimeException) { // 途中で Bluetooth がオフになった
                Log.w(TAG, "stopAdvertising (${e.javaClass.simpleName})")
            }
            advertiser = null
            callback = null
            last = null
        }
    }
}

/**
 * 再起動・アプリの更新の後に始め直す。Bluetooth の入れ直しは、その後で何かの機器がつながったときに気付ける
 * (ACL_CONNECTED は manifest で受けられる例外)。どの action も OS だけが送れる。
 */
class PhoneTenkoStarter : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> PhoneTenko.ensure(context)
            BluetoothDevice.ACTION_ACL_CONNECTED -> PhoneTenko.ensureStarted(context)
        }
    }
}

/** 15 分ごとの最後の受け皿。待ち受けが残っているかは OS に聞けないので、毎回始め直す。 */
class PhoneTenkoJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        PhoneTenko.ensure(this)
        return false
    }

    override fun onStopJob(params: JobParameters): Boolean = false
}
