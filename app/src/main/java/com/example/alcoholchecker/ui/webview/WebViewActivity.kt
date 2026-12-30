package com.example.alcoholchecker.ui.webview

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.hardware.usb.UsbManager
import android.provider.Settings
import android.content.pm.PackageManager
import android.net.Uri
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import java.security.MessageDigest
import com.example.alcoholchecker.ble.BleBridgeServer
import com.example.alcoholchecker.ble.BleDeviceManager
import com.example.alcoholchecker.ble.isBleGranted
import com.example.alcoholchecker.bluetooth.BtPairState
import com.example.alcoholchecker.bluetooth.BtPairing
import com.example.alcoholchecker.databinding.ActivityWebviewBinding
import com.example.alcoholchecker.net.AppEnvironment
import com.example.alcoholchecker.net.DeviceSettings
import com.example.alcoholchecker.net.DeviceToken
import com.example.alcoholchecker.net.EnvironmentStore
import com.example.alcoholchecker.net.SIGNALING_URL
import com.example.alcoholchecker.nfc.CardType
import com.example.alcoholchecker.nfc.NfcBridgeServer
import com.example.alcoholchecker.nfc.NfcReader
import com.example.alcoholchecker.alarm.SeatAlarm
import com.example.alcoholchecker.alarm.SeatAlarmPermissions
import com.example.alcoholchecker.call.CallEnd
import com.example.alcoholchecker.call.IncomingCallActivity
import com.example.alcoholchecker.call.IncomingCalls
import com.example.alcoholchecker.call.RoomWatcher
import com.example.alcoholchecker.screencapture.ScreenCaptureBridgeServer
import com.example.alcoholchecker.screencapture.ScreenCaptureService
import com.example.alcoholchecker.serial.Fc1200BridgeServer
import com.example.alcoholchecker.serial.UsbSerialManager
import com.example.alcoholchecker.service.WatchdogService
import android.media.projection.MediaProjectionManager
import org.java_websocket.server.WebSocketServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class WebViewActivity : AppCompatActivity() {

    private fun fileLog(msg: String) {
        try {
            val file = java.io.File(getExternalFilesDir(null), "provisioning.log")
            file.appendText("${System.currentTimeMillis()} [WebViewActivity] $msg\n")
        } catch (_: Exception) {}
        Log.w(TAG, msg)
    }

    private lateinit var binding: ActivityWebviewBinding

    private var nfcAdapter: NfcAdapter? = null
    private val nfcReader = NfcReader()
    private var nfcBridgeServer: NfcBridgeServer? = null

    private var bleDeviceManager: BleDeviceManager? = null
    private var bleBridgeServer: BleBridgeServer? = null
    private var isAutoRegistering = false

    private var usbSerialManager: UsbSerialManager? = null
    private var fc1200BridgeServer: Fc1200BridgeServer? = null

    private var screenCaptureBridgeServer: ScreenCaptureBridgeServer? = null

    private var roomWatcher: RoomWatcher? = null

    private var pendingLocalStorage: Map<String, String>? = null

    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        fileChooserCallback?.onReceiveValue(uris.toTypedArray())
        fileChooserCallback = null
    }

    private val blePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        bleAsking = false
        // 許可の画面と自動付与 (Device Owner) が重なると、結果は空でも権限は付いている
        if (isBleGranted(permissions) || hasBlePermissions()) {
            startBle()
        } else {
            Log.w(TAG, "BLE permissions denied")
            bleReset = false
            bleDeviceManager?.reportNoPermission()
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        pendingPermissionRequest?.let { request ->
            val granted = permissions.entries.all { it.value }
            if (granted) {
                request.grant(request.resources)
            } else {
                request.deny()
            }
            pendingPermissionRequest = null
        }
    }

    private var pendingPermissionRequest: PermissionRequest? = null

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Log.i(TAG, "RECORD_AUDIO permission granted: $granted")
        // Proceed with screen capture regardless of mic permission
        launchScreenCaptureIntent()
    }

    private val phonePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Log.i(TAG, "Phone permission granted: $granted")
        if (granted) {
            val number = getPhoneNumberInternal()
            if (number.isNotEmpty()) {
                binding.webView.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('phone-number', { detail: '${number.replace("'", "\\'")}' }))",
                    null
                )
            }
        }
    }

    private var qrPendingAfterPhonePermission = false

    private val phonePermissionForQrLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // 許可/拒否に関わらずQRスキャナーを起動
        if (qrPendingAfterPhonePermission) {
            qrPendingAfterPhonePermission = false
            launchQrScanner()
        }
    }

    private fun launchQrScanner() {
        val intent = Intent(this, com.example.alcoholchecker.qr.QrScannerActivity::class.java)
        qrScannerLauncher.launch(intent)
    }

    private val qrScannerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val qrValue = result.data?.getStringExtra(com.example.alcoholchecker.qr.QrScannerActivity.EXTRA_RESULT)
        val escaped = qrValue?.replace("\\", "\\\\")?.replace("'", "\\'") ?: ""
        binding.webView.evaluateJavascript(
            "window.dispatchEvent(new CustomEvent('qr-scanned', { detail: { value: '$escaped' } }))",
            null
        )
    }

    private val btPairing by lazy { BtPairing(this, ::emitBtPairResult) }
    private var btPairPendingAddress: String? = null

    // blePermissionLauncher は許可されると BLE 走査を始めるので使わない
    private val btPairPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val address = btPairPendingAddress
        btPairPendingAddress = null
        if (address != null) {
            // 要るのは CONNECT だけ。ほかを断られても、ペアリングは続ける
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
                btPairing.start(address)
            } else {
                emitBtPairResult(BtPairState.NO_PERMISSION)
            }
        }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun startBtPairing(address: String) {
        val missing = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_ADVERTISE) // PresenceBeacon の広告
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS) // UpdateCheckJob の通知
            }
        }.filterNot { hasPermission(it) }
        if (missing.isEmpty()) {
            btPairing.start(address)
            return
        }
        // 許可の画面が出ている間に呼び直されたら、アドレスだけ差し替える
        val alreadyAsking = btPairPendingAddress != null
        btPairPendingAddress = address
        if (!alreadyAsking) btPairPermissionLauncher.launch(missing.toTypedArray())
    }

    private fun emitBtPairResult(state: BtPairState) {
        Log.i(TAG, "bt-pair-result: ${state.wire}")
        binding.webView.evaluateJavascript(state.toScript(), null)
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val intent = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, result.data)
            }
            startForegroundService(intent)
            binding.webView.evaluateJavascript(
                "window.dispatchEvent(new CustomEvent('screen-capture-result', { detail: { success: true } }))",
                null
            )
        } else {
            binding.webView.evaluateJavascript(
                "window.dispatchEvent(new CustomEvent('screen-capture-result', { detail: { success: false } }))",
                null
            )
        }
    }

    // BASE_URL / API_URL は prod/staging で異なるため EnvironmentStore から動的解決する
    // (Refs ippoan/rust-alc-api#480)。SIGNALING_URL は環境で変わらない。
    private fun apiBase(): String = EnvironmentStore.apiBase(this)

    companion object {
        private const val TAG = "WebViewActivity"
        const val ACTION_NAVIGATE_TENKO = "com.example.alcoholchecker.NAVIGATE_TENKO"
        const val EXTRA_ROOM_ID = "extra_room_id"

        /** FCM settings_changed から呼ばれる: 設定を再取得して RoomWatcher/WatchdogService を制御 */
        @Volatile
        var activeInstance: WebViewActivity? = null
        fun refreshSettingsFromFcm() {
            activeInstance?.fetchDeviceSettingsAndAutoStart()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val previous = activeInstance
        activeInstance = this
        // 橋のポートと USB は 1 つしか無いので、下の準備より先に古い画面から引き継ぐ
        previous?.handOver()
        binding = ActivityWebviewBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Immersive full-screen mode
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        setupWebView()
        setupSwipeRefresh()
        setupBackNavigation()
        setupNfc()
        startNfcBridgeServer()
        // setupBle が許可を求める前に付けておく
        val isDeviceOwner = autoGrantPermissionsIfDeviceOwner()
        setupBle()
        setupSerial()
        setupScreenCapture()
        startWatchdogService()
        startHeartbeat()
        startBridgeHealthCheck()
        // Device Owner なら自動付与済み、それ以外はオーバーレイ権限を要求しない
        // (サイドロードアプリは設定UIから有効にできないため)
        requestCameraPermissionIfNeeded()
        requestNotificationPermissionIfNeeded()

        fileLog("isDeviceOwner=$isDeviceOwner, needsRegistration=${isDeviceOwnerNeedingRegistration()}")
        if (isDeviceOwnerNeedingRegistration()) {
            // Device Owner 未登録: オーバーレイ表示 → リトライ → 成功後に WebView ロード
            autoRegisterDeviceOwner()
        } else {
            // 通常モード or 登録済み Device Owner: 既存フロー
            fetchDeviceSettingsAndAutoStart()

            // App Link (device-claim) で起動された場合はそのURLを開く
            val deepLinkUrl = intent?.data?.toString()
            if (deepLinkUrl != null && deepLinkUrl.contains("/device-claim")) {
                applyEnvironmentFromDeepLink(deepLinkUrl)
                requestPhonePermissionIfNeeded()
                binding.webView.loadUrl(deepLinkUrl)
            } else if (savedInstanceState == null && intent?.action == ACTION_NAVIGATE_TENKO &&
                intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
            ) {
                // アプリが落ちているときに着信に出た。履歴から戻ったときは、終わった点呼へ入り直さない
                navigateToRemoteTenko(intent.getStringExtra(EXTRA_ROOM_ID))
            } else {
                binding.webView.loadUrl("${apiBase()}/")
            }
        }
        if (previous != null) binding.root.post { bringIncomingCallToFront() }
    }

    /**
     * QR や App Link から、別の task に 2 つ目の画面が開かれた。後から開いた方を使い、こちらは終わる。
     * onDestroy は新しい画面の準備より後に来るので、機器とポートはここで放す。
     */
    private fun handOver() {
        fileLog("another WebViewActivity opened, handing over")
        releaseDevices()
        destroyWebView()
        // task ごと消すと、上に載っている着信や QR の画面も消える
        finish()
    }

    private var webViewDestroyed = false

    /**
     * ページを終わらせる。放っておくと、画面が無くなった後もプロセスが在る限りページの処理と通信が続き、
     * 次に開いたときに二重起動とみなされる。端末登録の送信中なら、応答を保存し終えるまで待つ
     */
    private fun destroyWebView() {
        if (webViewDestroyed) return
        webViewDestroyed = true
        val webView = binding.webView
        val wait = if (webView.url?.contains("/device-claim") == true) 30_000L else 0L
        android.os.Handler(mainLooper).postDelayed({
            (webView.parent as? android.view.ViewGroup)?.removeView(webView)
            webView.destroy()
        }, wait)
    }

    /** 着信の画面は履歴に出ない。古い画面の task に残ったままだと、鳴っているのに出られなくなる */
    private fun bringIncomingCallToFront() {
        try {
            getSystemService(android.app.ActivityManager::class.java).appTasks
                .find { it.taskInfo?.topActivity?.className == IncomingCallActivity::class.java.name }
                ?.moveToFront()
        } catch (e: RuntimeException) {
            Log.w(TAG, "incoming call task not moved", e)
        }
    }

    /**
     * device-claim App Link の host (alc.ippoan.org / alc-staging.ippoan.org) から
     * [AppEnvironment] を確定し、変化があれば永続化する。
     * 以降の全 API 呼び出しは [apiBase] 経由でこの環境を参照する (Refs ippoan/rust-alc-api#480)。
     * 未知の host (env 判定不能) は何もしない (前回の環境を維持)。
     */
    private fun applyEnvironmentFromDeepLink(deepLinkUrl: String) {
        val host = runCatching { java.net.URI(deepLinkUrl).host }.getOrNull()
        val env = AppEnvironment.fromHost(host) ?: return
        if (env != EnvironmentStore.get(this)) {
            EnvironmentStore.set(this, env)
            DeviceToken.clearCache()
            // 環境切替時は前環境の device 資格情報を破棄する。device_id / settings_token /
            // FCM 登録済みマーク / kiosk credential は環境 (別 DB) ごとに別物で、残すと切替先で
            // 「別 id での WS 接続 / FCM 登録」になり WS未接続・FCM未 を引き起こす。直後の
            // device-claim が setDeviceId で新環境の値を再セットする (Refs ippoan/rust-alc-api#480)。
            getSharedPreferences("device_settings", MODE_PRIVATE).edit()
                .remove("device_id")
                .remove("settings_token")
                .remove("fcm_token_registered")
                .remove("auth_device_id")
                .remove("device_secret")
                .apply()
            stopRoomWatcher()
            fileLog("environment switched to $env (host=$host), cleared stale device creds")
        }
    }

    private fun startWatchdogService() {
        val cachedAlwaysOn = getSharedPreferences("device_settings", MODE_PRIVATE)
            .getBoolean("always_on", true)
        if (!cachedAlwaysOn) {
            Log.i(TAG, "Skipping WatchdogService (cached always_on=false)")
            return
        }
        val intent = Intent(this, WatchdogService::class.java)
        startForegroundService(intent)
    }

    private fun requestOverlayPermission() {
        if (!Settings.canDrawOverlays(this)) {
            android.app.AlertDialog.Builder(this)
                .setTitle("権限の許可が必要です")
                .setMessage("アプリがクラッシュした際に自動復帰するため、「他のアプリの上に重ねて表示」の権限を許可してください。")
                .setPositiveButton("設定を開く") { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                }
                .setNegativeButton("後で", null)
                .show()
        }
    }

    private fun requestCameraPermissionIfNeeded() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            cameraPermissionLauncher.launch(arrayOf(Manifest.permission.CAMERA))
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                androidx.core.app.ActivityCompat.requestPermissions(
                    this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001
                )
            }
        }
    }

    private fun startHeartbeat() {
        lifecycleScope.launch {
            while (isActive) {
                WatchdogService.sendHeartbeat()
                delay(30_000L)
            }
        }
    }

    private fun startBridgeHealthCheck() {
        lifecycleScope.launch {
            delay(60_000L) // 起動安定化待ち
            while (isActive) {
                delay(30_000L)
                checkAndRestartBridges()
            }
        }
    }

    private suspend fun checkAndRestartBridges() {
        data class BridgeInfo(val name: String, val port: Int, val restart: () -> Unit)
        val bridges = listOf(
            BridgeInfo("NFC", 9876) { restartNfcBridge() },
            BridgeInfo("BLE", 9877) { restartBleBridge() },
            BridgeInfo("FC-1200", 9878) { restartFc1200Bridge() },
            BridgeInfo("ScreenCapture", 8783) { restartScreenCaptureBridge() },
        )
        for (bridge in bridges) {
            val alive = withContext(Dispatchers.IO) {
                try {
                    java.net.Socket().use { s ->
                        s.connect(java.net.InetSocketAddress("127.0.0.1", bridge.port), 3000)
                    }
                    true
                } catch (_: Exception) { false }
            }
            if (released) return
            if (!alive) {
                Log.w(TAG, "${bridge.name} bridge dead, restarting")
                bridge.restart()
                binding.webView.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('bridge-restarted', {detail:{bridge:'${bridge.name.lowercase()}'}}))",
                    null
                )
            }
        }
    }

    private fun restartNfcBridge() {
        try { nfcBridgeServer?.stop(1000) } catch (_: Exception) {}
        startNfcBridgeServer()
    }

    private fun restartBleBridge() {
        try { bleBridgeServer?.stop(1000) } catch (_: Exception) {}
        startBleBridgeServer()
    }

    private fun restartFc1200Bridge() {
        val oldOnCommand = fc1200BridgeServer?.onCommand
        try { fc1200BridgeServer?.stop(1000) } catch (_: Exception) {}
        fc1200BridgeServer = Fc1200BridgeServer().apply {
            isReuseAddr = true
            connectionLostTimeout = 5
            onCommand = oldOnCommand
            startSafe(TAG, "FC-1200")
        }
    }

    private fun restartScreenCaptureBridge() {
        val oldOnCommand = screenCaptureBridgeServer?.onCommand
        try { screenCaptureBridgeServer?.stop(1000) } catch (_: Exception) {}
        screenCaptureBridgeServer = ScreenCaptureBridgeServer().apply {
            isReuseAddr = true
            connectionLostTimeout = 5
            onCommand = oldOnCommand
            startSafe(TAG, "ScreenCapture")
        }
        ScreenCaptureService.bridgeServer = screenCaptureBridgeServer
    }

    private fun setupNfc() {
        nfcAdapter = NfcAdapter.getDefaultAdapter(this)
        if (nfcAdapter == null) {
            Log.w(TAG, "NFC not available on this device")
            return
        }
        // config.xml=false でガイド常時表示、showNfcGuide で3秒表示→forceDisable で消す
    }

    private fun setNfcReadingPositionGuide(visible: Boolean) {
        val nfc = nfcAdapter ?: return
        try {
            val extra = jp.kyocera.nfc_extras.NfcAdapterExtras()
            Log.e(TAG, "NFC guide: setting visible=$visible (forceDisable=${!visible})")
            extra.forceDisableNfcReadingPositionGuide(nfc, !visible)
            Log.e(TAG, "NFC guide: set successfully")
        } catch (e: Throwable) {
            // KYOCERA 以外の端末では IncompatibleClassChangeError 等が発生するため無視
            Log.w(TAG, "NFC reading position guide not supported", e)
        }
    }

    private fun startNfcBridgeServer() {
        nfcBridgeServer = NfcBridgeServer().apply {
            isReuseAddr = true
            connectionLostTimeout = 5
            startSafe(TAG, "NFC")
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            val controller = WindowInsetsControllerCompat(window, binding.root)
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onResume() {
        super.onResume()
        enableNfcForegroundDispatch()
        WatchdogService.sendHeartbeat()
        SeatAlarm.onAppOpened(this)
        showSeatAlarmHint()

        // プロビジョニング後の初回 onCreate で自動登録が動かなかった場合のリカバリ
        if (!isAutoRegistering && isDeviceOwnerNeedingRegistration()) {
            fileLog("onResume: retrying auto-registration")
            autoRegisterDeviceOwner()
        }
    }

    /** 席の警報に要る許可が足りないときの案内 (Device Owner には出ない) */
    private fun showSeatAlarmHint() {
        val missing = SeatAlarmPermissions.hint(this)
        binding.seatAlarmHint.visibility = if (missing == null) View.GONE else View.VISIBLE
        if (missing == null) return
        binding.seatAlarmHintText.text = missing.message
        binding.seatAlarmHintOpen.setOnClickListener {
            try {
                startActivity(missing.settings)
            } catch (e: android.content.ActivityNotFoundException) {
                Log.w(TAG, "no settings screen for seat alarm permission", e)
            }
        }
        binding.seatAlarmHintClose.setOnClickListener {
            SeatAlarmPermissions.dismissHint(this)
            binding.seatAlarmHint.visibility = View.GONE
        }
    }

    override fun onPause() {
        super.onPause()
        disableNfcForegroundDispatch()
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
        releaseDevices()
        destroyWebView()
    }

    /** [releaseDevices] の後は、遅れて届いた応答や許可の結果で機器・着信の待ち受けを始めない */
    private var released = false

    /** 機器・橋のポート・着信の待ち受けを放す。2 回目は何もしない (引き継いだ画面の分を止めない) */
    private fun releaseDevices() {
        if (released) return
        released = true
        btPairing.cancel()
        bleDeviceManager?.release()
        bleDeviceManager = null
        usbSerialManager?.destroy()
        usbSerialManager = null
        stopBridge(bleBridgeServer, "BLE")
        bleBridgeServer = null
        stopBridge(nfcBridgeServer, "NFC")
        nfcBridgeServer = null
        stopBridge(fc1200BridgeServer, "FC-1200")
        fc1200BridgeServer = null
        stopBridge(screenCaptureBridgeServer, "ScreenCapture")
        screenCaptureBridgeServer = null
        stopScreenCapture()
        stopRoomWatcher()
    }

    private fun stopBridge(server: WebSocketServer?, name: String) {
        try {
            server?.stop(1000)
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping $name bridge server", e)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)

        // USB デバイス接続時に再スキャン
        if (UsbManager.ACTION_USB_DEVICE_ATTACHED == intent.action) {
            Log.i(TAG, "USB device attached, scanning for serial devices")
            usbSerialManager?.scanAndConnect()
            return
        }

        // App Link で既存アクティビティに戻ってきた場合
        val deepLinkUrl = intent?.data?.toString()
        if (deepLinkUrl != null && deepLinkUrl.contains("/device-claim")) {
            applyEnvironmentFromDeepLink(deepLinkUrl)
            requestPhonePermissionIfNeeded()
            binding.webView.loadUrl(deepLinkUrl)
            return
        }

        if (intent.action == ACTION_NAVIGATE_TENKO) {
            val roomId = intent.getStringExtra(EXTRA_ROOM_ID)
            Log.i(TAG, "Navigating to remote tenko: roomId=$roomId")
            navigateToRemoteTenko(roomId)
            return
        }

        if (NfcAdapter.ACTION_TECH_DISCOVERED == intent.action ||
            NfcAdapter.ACTION_TAG_DISCOVERED == intent.action ||
            NfcAdapter.ACTION_NDEF_DISCOVERED == intent.action
        ) {
            @Suppress("DEPRECATION")
            val tag = intent.getParcelableExtra<Tag>(NfcAdapter.EXTRA_TAG) ?: return
            handleNfcTag(tag)
        }
    }

    private fun navigateToRemoteTenko(roomId: String?) {
        val prefs = getSharedPreferences("device_settings", MODE_PRIVATE)
        val deviceId = prefs.getString("device_id", null)

        if (deviceId.isNullOrEmpty()) {
            // デバイス未登録 → 通常遷移
            binding.webView.loadUrl("${apiBase()}/")
            return
        }

        // デバイス設定を取得して管理者権限チェック
        lifecycleScope.launch {
            val hasManagerRole = checkDeviceManagerRole(deviceId)
            val url = if (hasManagerRole) {
                if (roomId != null) "${apiBase()}/?mode=incoming_call&room=$roomId"
                else "${apiBase()}/?mode=incoming_call"
            } else {
                "${apiBase()}/"
            }
            runOnUiThread { binding.webView.loadUrl(url) }
        }
    }

    private suspend fun checkDeviceManagerRole(deviceId: String): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                val url = java.net.URL("${apiBase()}/api/devices/settings/$deviceId")
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                getSharedPreferences("device_settings", MODE_PRIVATE)
                    .getString("settings_token", null)
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { conn.setRequestProperty("X-Device-Token", it) }
                // device JWT (lockdown 対応、Refs rust-alc-api#434 caller #5)。無ければ付けない。
                DeviceToken.get(this@WebViewActivity)
                    ?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
                try {
                    if (conn.responseCode != 200) return@withContext false
                    val json = conn.inputStream.bufferedReader().readText()
                    val obj = org.json.JSONObject(json)
                    val roles = obj.optJSONArray("last_login_employee_role")
                    if (roles != null) {
                        for (i in 0 until roles.length()) {
                            val role = roles.getString(i)
                            if (role == "manager" || role == "admin") return@withContext true
                        }
                    }
                    false
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                Log.w(TAG, "checkDeviceManagerRole failed", e)
                false
            }
        }
    }

    private fun enableNfcForegroundDispatch() {
        val adapter = nfcAdapter ?: return
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, javaClass).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_MUTABLE
        )
        adapter.enableForegroundDispatch(this, pendingIntent, null, null)
    }

    private fun disableNfcForegroundDispatch() {
        nfcAdapter?.disableForegroundDispatch(this)
    }

    private fun handleNfcTag(tag: Tag) {
        lifecycleScope.launch {
            val cardData = withContext(Dispatchers.IO) {
                nfcReader.readCard(tag)
            }

            Log.i(TAG, "NFC card read: type=${cardData.cardType}, id=${cardData.cardId}")

            val server = nfcBridgeServer ?: return@launch

            when (cardData.cardType) {
                CardType.DRIVER_LICENSE -> {
                    server.broadcastLicenseRead(cardData)
                }
                else -> {
                    server.broadcastNfcRead(cardData.cardId)
                }
            }

            Toast.makeText(
                this@WebViewActivity,
                "NFC: カード読み取り完了",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun startBleBridgeServer() {
        bleBridgeServer = BleBridgeServer().apply {
            isReuseAddr = true
            connectionLostTimeout = 5
            onCommand = { command ->
                runOnUiThread {
                    when (command) {
                        "scan" -> onBleRequested(reset = false)
                        "reset" -> onBleRequested(reset = true)
                        "stop" -> if (isDeviceOwner) bleDeviceManager?.stopScan() else releaseBle()
                    }
                }
            }
            onNoClients = {
                runOnUiThread {
                    // 待っている間に、読み直したページがつながっていることがある
                    if (!isDeviceOwner && bleBridgeServer?.connections.isNullOrEmpty()) releaseBle()
                }
            }
            startSafe(TAG, "BLE")
        }
    }

    private fun setupBle() {
        // Start BLE bridge WebSocket server
        startBleBridgeServer()

        // Setup BLE device manager
        bleDeviceManager = BleDeviceManager(this, always = isDeviceOwner).apply {
            onDataReceived = { json ->
                bleBridgeServer?.broadcastData(json)
            }
        }

        // キオスクだけが、開いたらすぐ探す。ほかの端末は、測定の画面が頼むまで許可も求めない
        if (isDeviceOwner) startBleWithPermission()
    }

    private val isDeviceOwner: Boolean by lazy {
        getSystemService(android.app.admin.DevicePolicyManager::class.java)?.isDeviceOwnerApp(packageName) == true
    }

    // 下の 3 つはメインスレッドだけで触る
    /** 測定の画面が探すよう頼んでいる ("scan"・"reset" から "stop" まで) */
    private var bleWanted = false

    /** 許可の画面から戻った後に、つなぎ直す ("reset") か */
    private var bleReset = false

    /** 許可の画面を出している。重ねて頼むと、空の結果が返る */
    private var bleAsking = false

    /** 測定の画面が、体温計・血圧計を探すよう頼んだ */
    private fun onBleRequested(reset: Boolean) {
        // 裏にいる間は機器をつかまない
        if (!isDeviceOwner && !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return
        bleWanted = true
        bleReset = bleReset || reset
        startBleWithPermission()
    }

    /** 近くのキオスクが使えるように、機器を放す。次に頼まれるまでつながない */
    private fun releaseBle() {
        bleWanted = false
        bleReset = false
        bleDeviceManager?.release()
    }

    override fun onStop() {
        super.onStop()
        if (!isDeviceOwner) releaseBle()
    }

    private val blePermissions: Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun hasBlePermissions(): Boolean = blePermissions.all { hasPermission(it) }

    private fun startBleWithPermission() {
        if (hasBlePermissions()) {
            startBle()
        } else if (!bleAsking) {
            bleAsking = true
            blePermissionLauncher.launch(blePermissions)
        }
    }

    private fun startBle() {
        // 許可の画面を出している間に、測定の画面が閉じられた
        if (!isDeviceOwner && !bleWanted) return
        val ble = bleDeviceManager ?: return
        ble.enable()
        if (bleReset) ble.resetAndRescan() else ble.startScan()
        bleReset = false
    }

    private fun setupSerial() {
        fc1200BridgeServer = Fc1200BridgeServer().apply {
            isReuseAddr = true
            connectionLostTimeout = 5
            onCommand = { command ->
                runOnUiThread {
                    usbSerialManager?.handleCommand(command)
                }
            }
            startSafe(TAG, "FC-1200")
        }

        usbSerialManager = UsbSerialManager(this).apply {
            onEvent = { json ->
                fc1200BridgeServer?.broadcastData(json)
            }
            start()
        }
    }

    private fun setupScreenCapture() {
        screenCaptureBridgeServer = ScreenCaptureBridgeServer().apply {
            isReuseAddr = true
            connectionLostTimeout = 5
            onCommand = { command ->
                if (command == "stop") {
                    runOnUiThread { stopScreenCapture() }
                }
            }
            startSafe(TAG, "ScreenCapture")
        }
        ScreenCaptureService.bridgeServer = screenCaptureBridgeServer
    }

    private fun requestScreenCapture() {
        // Ensure RECORD_AUDIO permission is granted before starting screen capture
        // so that getUserMedia({audio}) works for mic in WebRTC
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            launchScreenCaptureIntent()
        }
    }

    private fun launchScreenCaptureIntent() {
        val projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            projectionManager.createScreenCaptureIntent(
                android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay()
            )
        } else {
            projectionManager.createScreenCaptureIntent()
        }
        screenCaptureLauncher.launch(intent)
    }

    private fun stopScreenCapture() {
        stopService(Intent(this, ScreenCaptureService::class.java))
        Log.i(TAG, "Screen capture stopped")
    }

    @SuppressLint("HardwareIds")
    private fun getPhoneNumberInternal(): String {
        return try {
            val telManager = getSystemService(TELEPHONY_SERVICE) as android.telephony.TelephonyManager

            // Try TelephonyManager.line1Number (works with READ_PHONE_NUMBERS or READ_PHONE_STATE)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_NUMBERS)
                == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE)
                == PackageManager.PERMISSION_GRANTED) {
                @Suppress("DEPRECATION")
                return telManager.line1Number ?: ""
            }

            ""
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get phone number", e)
            ""
        }
    }

    private fun requestPhonePermissionIfNeeded() {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_PHONE_NUMBERS
        } else {
            Manifest.permission.READ_PHONE_STATE
        }
        if (ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED) {
            phonePermissionLauncher.launch(permission)
        }
    }

    private fun autoGrantPermissionsIfDeviceOwner(): Boolean {
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(packageName)) return false

        val componentName = ComponentName(this, com.example.alcoholchecker.admin.AppDeviceAdminReceiver::class.java)
        val permissions = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
        )
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_SCAN)
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            permissions.add(Manifest.permission.READ_PHONE_NUMBERS)
        } else {
            permissions.add(Manifest.permission.READ_PHONE_STATE)
        }

        for (perm in permissions) {
            val granted = dpm.setPermissionGrantState(
                componentName, packageName, perm,
                android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
            )
            Log.w(TAG, "Auto-grant $perm: $granted")
        }
        return true
    }

    private fun isDeviceOwnerNeedingRegistration(): Boolean {
        val dpm = getSystemService(DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(packageName)) return false
        val prefs = getSharedPreferences("device_settings", MODE_PRIVATE)
        val deviceId = prefs.getString("device_id", null)
        return deviceId.isNullOrEmpty()
    }

    private fun autoRegisterDeviceOwner() {
        isAutoRegistering = true
        val prefs = getSharedPreferences("device_settings", MODE_PRIVATE)

        // プロビジョニング extras から registration_code を取得
        val registrationCode = prefs.getString("registration_code", null)
        fileLog("autoRegisterDeviceOwner: registration_code=${registrationCode != null}")
        if (registrationCode.isNullOrEmpty()) {
            fileLog("No registration_code — loading WebView as fallback")
            binding.webView.loadUrl("${apiBase()}/")
            fetchDeviceSettingsAndAutoStart()
            return
        }

        val deviceName = prefs.getString("device_name", null) ?: android.os.Build.MODEL

        // 登録オーバーレイ表示
        binding.registrationOverlay.visibility = android.view.View.VISIBLE
        binding.registrationStatusText.text = "デバイス登録中..."

        fileLog("Device Owner auto-registration starting with code=${registrationCode.take(4)}...")

        lifecycleScope.launch {
            var attempt = 0
            val maxAttempts = 10
            var delayMs = 2000L

            while (attempt < maxAttempts) {
                attempt++
                fileLog("attempt $attempt/$maxAttempts")
                runOnUiThread {
                    binding.registrationStatusText.text = "デバイス登録中... ($attempt/$maxAttempts)"
                }

                try {
                    val result = withContext(Dispatchers.IO) {
                        val url = java.net.URL("${apiBase()}/api/devices/register/claim")
                        val conn = url.openConnection() as java.net.HttpURLConnection
                        conn.requestMethod = "POST"
                        conn.setRequestProperty("Content-Type", "application/json")
                        conn.doOutput = true
                        conn.connectTimeout = 10_000
                        conn.readTimeout = 10_000

                        val body = org.json.JSONObject().apply {
                            put("registration_code", registrationCode)
                            put("device_name", deviceName)
                        }
                        conn.outputStream.use { it.write(body.toString().toByteArray()) }

                        try {
                            val code = conn.responseCode
                            if (code != 200) {
                                val errorBody = try { conn.errorStream?.bufferedReader()?.readText() } catch (_: Exception) { null }
                                fileLog("attempt $attempt failed: HTTP $code $errorBody")
                                return@withContext null
                            }
                            val responseText = conn.inputStream.bufferedReader().readText()
                            fileLog("attempt $attempt response: $responseText")
                            org.json.JSONObject(responseText)
                        } finally {
                            conn.disconnect()
                        }
                    }

                    if (result != null) {
                        val deviceId = result.optString("device_id", "")
                        val tenantId = result.optString("tenant_id", "")
                        // settings_token: 旧 backend は返さない (空のまま動作継続 = 移行期互換)
                        val settingsToken = result.optString("settings_token", "")
                        // device credential (auth-worker device JWT 用、Refs rust-alc-api#434 caller #5)。
                        // 旧 backend は返さない (空のまま = 従来 X-Device-Token 経路で継続)。
                        val authDeviceId = result.optString("auth_device_id", "")
                        val deviceSecret = result.optString("device_secret", "")
                        fileLog("parsed: device_id=$deviceId, tenant_id=$tenantId, settings_token=${settingsToken.isNotEmpty()}, device_cred=${authDeviceId.isNotEmpty() && deviceSecret.isNotEmpty()}")
                        if (deviceId.isNotEmpty()) {
                            // 登録成功
                            prefs.edit()
                                .putString("device_id", deviceId)
                                .remove("registration_code")
                                .apply {
                                    if (settingsToken.isNotEmpty()) {
                                        putString("settings_token", settingsToken)
                                    } else {
                                        remove("settings_token")
                                    }
                                    // device credential は返ってきた時だけ保存 (空で上書き・削除しない)。
                                    if (authDeviceId.isNotEmpty() && deviceSecret.isNotEmpty()) {
                                        putString("auth_device_id", authDeviceId)
                                        putString("device_secret", deviceSecret)
                                    }
                                }
                                .apply()

                            fileLog("SUCCESS: device_id=$deviceId saved")

                            runOnUiThread {
                                binding.registrationOverlay.visibility = android.view.View.GONE
                                // onPageFinished で正しいオリジンで localStorage をセットする
                                pendingLocalStorage = buildMap {
                                    put("alc_device_tenant_id", tenantId)
                                    put("alc_device_id", deviceId)
                                    if (settingsToken.isNotEmpty()) {
                                        put("alc_device_settings_token", settingsToken)
                                    }
                                    // web app 側 useDeviceToken.ts (KIOSK_DEVICE_ID_KEY /
                                    // KIOSK_DEVICE_SECRET_KEY) が読む kiosk device credential。
                                    // これが無いと getDeviceJwt() が常に null → 測定送信等の
                                    // data API が X-Tenant-ID 直叩きに倒れ、lockdown 後 403 になる
                                    // (Refs ippoan/rust-alc-api#480)。
                                    if (authDeviceId.isNotEmpty() && deviceSecret.isNotEmpty()) {
                                        put("alc_kiosk_device_id", authDeviceId)
                                        put("alc_kiosk_device_secret", deviceSecret)
                                    }
                                }
                                binding.webView.loadUrl("${apiBase()}/")
                                fetchDeviceSettingsAndAutoStart()
                            }
                            return@launch // 成功 — ループ終了
                        }
                    }
                } catch (e: Exception) {
                    fileLog("attempt $attempt error: ${e.message}")
                }

                // 指数バックオフ: 2s, 4s, 8s, 16s, 30s cap
                delay(delayMs)
                delayMs = (delayMs * 2).coerceAtMost(30_000L)
            }

            // 全リトライ失敗
            Log.e(TAG, "Device Owner auto-registration failed after $maxAttempts attempts")
            runOnUiThread {
                binding.registrationStatusText.text = "デバイス登録に失敗しました\nアプリを再起動してください"
                // 5秒後にフォールバックで WebView 読み込み
                binding.root.postDelayed({
                    binding.registrationOverlay.visibility = android.view.View.GONE
                    binding.webView.loadUrl("${apiBase()}/")
                }, 5000)
            }
        }
    }

    private fun fetchDeviceSettingsAndAutoStart() {
        val prefs = getSharedPreferences("device_settings", MODE_PRIVATE)
        val deviceId = prefs.getString("device_id", null)
        if (deviceId.isNullOrEmpty()) {
            Log.w(TAG, "No device_id — skipping auto-start")
            return
        }

        lifecycleScope.launch {
            try {
                val response = withContext(Dispatchers.IO) {
                    val url = java.net.URL("${apiBase()}/api/devices/settings/$deviceId")
                    val conn = url.openConnection() as java.net.HttpURLConnection
                    conn.connectTimeout = 5000
                    conn.readTimeout = 5000
                    prefs.getString("settings_token", null)
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { conn.setRequestProperty("X-Device-Token", it) }
                    // device JWT (lockdown 対応、Refs rust-alc-api#434 caller #5)。無ければ付けない。
                    DeviceToken.get(this@WebViewActivity)
                        ?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
                    try {
                        if (conn.responseCode != 200) {
                            Log.w(TAG, "Device settings API returned ${conn.responseCode}")
                            return@withContext null
                        }
                        conn.inputStream.bufferedReader().readText()
                    } finally {
                        conn.disconnect()
                    }
                }

                // 設定 API が非200/取得不能 (staging は device JWT が無く 401/403) でも、
                // アプリ起動中は always_on に関係なく WS を張る (device_id は present)。
                // 以前は `?: return@launch` でここで即 return し、RoomWatcher が一切
                // 起動しなかった (staging で着信 WS が繋がらない主因、Refs rust-alc-api#480)。
                if (response == null) {
                    Log.i(TAG, "settings unavailable — starting RoomWatcher anyway (device_id present)")
                    runOnUiThread { startRoomWatcher() }
                    registerFcmTokenIfNeeded(deviceId)
                    return@launch
                }

                // 保存しておくと、オフラインのときにも使える
                val settings = DeviceSettings.save(this@WebViewActivity, response)
                val status = settings.status
                val alwaysOn = settings.alwaysOn

                // RoomWatcher (アプリ内 WS) は起動中は always_on に関係なく常時接続する。
                // always_on はバックグラウンド常駐 (WatchdogService) のみを制御する。
                // (以前は shouldRun = active && alwaysOn で、always_on=false だと
                //  アプリ起動中でも WS が張られず着信できなかった。)
                if (status == "active") {
                    // 常時接続 (着信ON/OFFはサーバー側 shouldNotify() で制御、テスト着信は常に通る)
                    runOnUiThread { startRoomWatcher() }
                    Log.i(TAG, "Auto-started RoomWatcher (call_enabled=${settings.callEnabled}, always_on=$alwaysOn, filtering is server-side)")
                    if (!alwaysOn) {
                        // WS は張ったまま、バックグラウンド常駐だけ止める
                        Log.i(TAG, "always_on=false — stopping WatchdogService (background) only")
                        stopService(Intent(this@WebViewActivity, WatchdogService::class.java))
                    }
                } else {
                    Log.i(TAG, "status=$status — not starting RoomWatcher")
                    runOnUiThread { stopRoomWatcher() }
                }
                // FCM トークン登録 + バージョン報告は always_on / RoomWatcher に依存させない。
                // FCM は着信のフォールバック配信経路なので always_on=OFF でも登録しておく
                // (以前は if(shouldRun) 内にあり「常時起動なのに FCM未」の原因になっていた)。
                if (status == "active") {
                    registerFcmTokenIfNeeded(deviceId)
                    reportVersionToBackend(deviceId)
                }
                // Watchdog状態 (バックグラウンド常駐 = active && always_on) をバックエンドに報告
                reportWatchdogState(deviceId, status == "active" && alwaysOn)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to fetch device settings: ${e.message}")
                // オフラインフォールバック: 設定取得に失敗しても、アプリ起動中は
                // always_on に関係なく WS を張る (device_id はこの時点で present)。
                runOnUiThread { startRoomWatcher() }
                Log.i(TAG, "Auto-started RoomWatcher from fallback (offline, always_on ignored)")
                // 設定取得に失敗しても FCM 登録は試みる (着信フォールバック経路の確保)
                registerFcmTokenIfNeeded(deviceId)
            }
        }
    }

    private fun registerFcmTokenIfNeeded(deviceId: String) {
        com.google.firebase.messaging.FirebaseMessaging.getInstance().token
            .addOnSuccessListener { token ->
                val prefs = getSharedPreferences("device_settings", MODE_PRIVATE)
                val registeredToken = prefs.getString("fcm_token_registered", null)
                if (token != registeredToken) {
                    Log.w(TAG, "Registering FCM token (token changed or not yet registered)")
                    com.example.alcoholchecker.fcm.MyFirebaseMessagingService.TokenRegistrar
                        .register(this, deviceId, token)
                } else {
                    Log.w(TAG, "FCM token already registered — skip")
                }
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "Failed to get FCM token: ${e.message}")
            }
    }

    private fun reportWatchdogState(deviceId: String, running: Boolean) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val url = java.net.URL("${apiBase()}/api/devices/report-watchdog")
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "PUT"
                conn.setRequestProperty("Content-Type", "application/json")
                // device JWT (lockdown 対応、Refs rust-alc-api#434 caller #5)。無ければ付けない。
                DeviceToken.get(this@WebViewActivity)
                    ?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
                conn.doOutput = true
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                val body = """{"device_id":"$deviceId","running":$running}"""
                conn.outputStream.use { it.write(body.toByteArray()) }
                val code = conn.responseCode
                Log.i(TAG, "reportWatchdogState: running=$running HTTP $code")
                conn.disconnect()
            } catch (e: Exception) {
                Log.w(TAG, "reportWatchdogState failed: ${e.message}")
            }
        }
    }

    private fun reportVersionToBackend(deviceId: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val info = packageManager.getPackageInfo(packageName, 0)
                val versionCode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    info.longVersionCode.toInt()
                } else {
                    @Suppress("DEPRECATION")
                    info.versionCode
                }
                val versionName = info.versionName ?: "unknown"

                val dpm = getSystemService(DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
                val isDeviceOwner = dpm.isDeviceOwnerApp(packageName)
                val isDevDevice = getSharedPreferences("device_settings", MODE_PRIVATE)
                    .getBoolean("is_dev_device", false)

                val url = java.net.URL("${apiBase()}/api/devices/report-version")
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "PUT"
                conn.setRequestProperty("Content-Type", "application/json")
                // device JWT (lockdown 対応、Refs rust-alc-api#434 caller #5)。無ければ付けない。
                DeviceToken.get(this@WebViewActivity)
                    ?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
                conn.doOutput = true
                conn.connectTimeout = 10_000
                conn.readTimeout = 10_000

                val body = """{"device_id":"$deviceId","version_code":$versionCode,"version_name":"$versionName","is_device_owner":$isDeviceOwner,"is_dev_device":$isDevDevice}"""
                conn.outputStream.use { it.write(body.toByteArray()) }

                val code = conn.responseCode
                Log.i(TAG, "Version reported: HTTP $code (v$versionName/$versionCode, owner=$isDeviceOwner, dev=$isDevDevice)")
                conn.disconnect()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to report version: ${e.message}")
            }
        }
    }

    private fun startRoomWatcher() {
        if (released) return
        roomWatcher?.let {
            // 端末の鍵が入った直後など。長い待ちに入っていれば、すぐ繋ぎ直す
            it.reconnectNow()
            return
        }
        roomWatcher = RoomWatcher(this).apply {
            onNewRoom = { roomId ->
                Log.i(TAG, "New tenko room: $roomId")
                IncomingCalls.showTenko(this@WebViewActivity, roomId, fromList = true)
            }
            onRoomAnswered = { roomId ->
                Log.i(TAG, "Room answered: $roomId → dismissing incoming call if showing")
                IncomingCalls.end(this@WebViewActivity, roomId, CallEnd.ANSWERED_ELSEWHERE)
            }
            onConnectionStateChanged = { connected ->
                runOnUiThread {
                    binding.webView.evaluateJavascript(
                        "window.dispatchEvent(new CustomEvent('ws-connection-changed', { detail: { connected: $connected } }))",
                        null
                    )
                }
            }
            start()
        }
        Log.i(TAG, "RoomWatcher started")
    }

    private fun stopRoomWatcher() {
        roomWatcher?.stop()
        roomWatcher = null
        Log.i(TAG, "RoomWatcher stopped")
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun setCallEnabled(enabled: Boolean) {
            Log.i(TAG, "setCallEnabled: $enabled")
            runOnUiThread {
                if (enabled) {
                    startRoomWatcher()
                    Toast.makeText(this@WebViewActivity, "着信通知 ON", Toast.LENGTH_SHORT).show()
                } else {
                    stopRoomWatcher()
                    Toast.makeText(this@WebViewActivity, "着信通知 OFF", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun isCallEnabled(): Boolean {
            return roomWatcher != null
        }

        @JavascriptInterface
        fun isCallConnected(): Boolean {
            return roomWatcher?.isConnected == true
        }

        /** 診断用: FCM の状態を JSON で返す (デバイス設定タブの状態表示用)。
         *  token_present = Firebase トークンを取得済みか、registered = backend 登録済みか。 */
        @JavascriptInterface
        fun getFcmStatus(): String {
            val prefs = getSharedPreferences("device_settings", MODE_PRIVATE)
            val token = prefs.getString("fcm_token", null)
            val registered = prefs.getString("fcm_token_registered", null)
            val tokenPresent = !token.isNullOrEmpty()
            // token と registered が一致していれば「登録済み」(token 変更後の未再登録を区別)。
            val isRegistered = tokenPresent && token == registered
            return """{"token_present":$tokenPresent,"registered":$isRegistered}"""
        }

        @SuppressLint("HardwareIds")
        @JavascriptInterface
        fun getAndroidId(): String {
            return Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
        }

        @JavascriptInterface
        fun setDeviceId(deviceId: String) {
            Log.i(TAG, "setDeviceId: $deviceId")
            getSharedPreferences("device_settings", MODE_PRIVATE)
                .edit()
                .putString("device_id", deviceId)
                .remove("fcm_token_registered")  // 新デバイスにFCMトークンを再登録させる
                .remove("settings_token")  // 旧デバイスの token は無効 — setSettingsToken で再設定される
                .apply()
            // デバイス登録直後に着信設定を取得してRoomWatcherを起動
            runOnUiThread { (activeInstance ?: this@WebViewActivity).fetchDeviceSettingsAndAutoStart() }
        }

        @JavascriptInterface
        fun getDeviceId(): String {
            return getSharedPreferences("device_settings", MODE_PRIVATE)
                .getString("device_id", "") ?: ""
        }

        /** re-pair (再認証) の TOFU hardware bind 用識別子 (Refs rust-alc-api#495 PR4)。
         *  ANDROID_ID の生値は端末に一意な識別子として外部送出しない方針のため、
         *  SHA-256 ハッシュを送る (backend の `devices.hardware_id` は「ANDROID_ID の
         *  SHA-256、生値保存しない」設計、docs/plan-device-repair.md 参照)。
         *  取得失敗時は空文字を返し、web 側は web install id にフォールバックする。 */
        @JavascriptInterface
        fun getHardwareId(): String {
            return try {
                val androidId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
                if (androidId.isNullOrEmpty()) return ""
                val digest = MessageDigest.getInstance("SHA-256").digest(androidId.toByteArray())
                digest.joinToString("") { "%02x".format(it) }
            } catch (e: Exception) {
                Log.w(TAG, "getHardwareId failed: ${e.message}")
                ""
            }
        }

        /** WebView (alc-app) の appVersion (NUXT_PUBLIC_APP_VERSION、staging=commit SHA /
         *  release=tag) を native に渡す。診断ログの web= に出して web/native の版ズレを
         *  observability だけで判別するため。旧 web は呼ばない (guard 済) (Refs rust-alc-api#480)。 */
        @JavascriptInterface
        fun setWebVersion(version: String) {
            getSharedPreferences("device_settings", MODE_PRIVATE)
                .edit().putString("web_app_version", version).apply()
        }

        /** web claim フローで得た auth-worker device credential を native に渡す。
         *  DeviceToken がこれを使って device JWT を mint する (lockdown 対応、
         *  Refs rust-alc-api#434 / #480)。無いと settings / register-fcm-token 等の
         *  認証必須呼び出しが 403 になり FCM 登録が通らない。
         *
         *  呼び出し順の注意: setDeviceId が settings_token / fcm marker を remove するため、
         *  web 側は setDeviceId → setSettingsToken → setDeviceCredential の順で呼ぶこと。
         *  空文字を渡すと credential を削除する (登録解除時)。値は log に出さない (presence のみ)。
         *  write-only: 対応する getter は意図的に用意しない。 */
        @JavascriptInterface
        fun setDeviceCredential(authDeviceId: String, deviceSecret: String) {
            Log.i(TAG, "setDeviceCredential: present=${authDeviceId.isNotEmpty() && deviceSecret.isNotEmpty()}")
            getSharedPreferences("device_settings", MODE_PRIVATE).edit().apply {
                if (authDeviceId.isNotEmpty() && deviceSecret.isNotEmpty()) {
                    putString("auth_device_id", authDeviceId)
                    putString("device_secret", deviceSecret)
                } else {
                    remove("auth_device_id")
                    remove("device_secret")
                }
            }.apply()
            DeviceToken.clearCache()
            // setDeviceId が credential 無しで走らせた設定取得を再実行する。
            // registerFcmTokenIfNeeded は成功時マーカーで skip 判定するので冪等
            // (403 で失敗していた登録だけが device JWT 付きで再試行される)。
            runOnUiThread { (activeInstance ?: this@WebViewActivity).fetchDeviceSettingsAndAutoStart() }
        }

        /** 端末登録を native 側で完全にリセットする (デバイス設定タブのリセットボタン用)。
         *  device_id / settings_token / FCM 登録済みマーク / kiosk credential を消し、
         *  RoomWatcher を停止する。WebView 側の localStorage は呼び出し元 (deactivateDevice)
         *  がクリアする。再登録すると新しい device_id が setDeviceId で入る
         *  (Refs ippoan/rust-alc-api#480)。 */
        @JavascriptInterface
        fun resetDeviceRegistration() {
            Log.i(TAG, "resetDeviceRegistration")
            getSharedPreferences("device_settings", MODE_PRIVATE).edit()
                .remove("device_id")
                .remove("settings_token")
                .remove("fcm_token_registered")
                .remove("auth_device_id")
                .remove("device_secret")
                .apply()
            DeviceToken.clearCache()
            runOnUiThread { stopRoomWatcher() }
        }

        /** WebView (alc-app) の登録フローで得た settings_token を native 側に同期する。
         *  空文字で削除 (登録解除時)。setDeviceId の後に呼ぶこと。 */
        @JavascriptInterface
        fun setSettingsToken(token: String) {
            Log.i(TAG, "setSettingsToken: present=${token.isNotEmpty()}")
            getSharedPreferences("device_settings", MODE_PRIVATE)
                .edit()
                .apply {
                    if (token.isNotEmpty()) putString("settings_token", token)
                    else remove("settings_token")
                }
                .apply()
        }

        @JavascriptInterface
        fun getSettingsToken(): String {
            return getSharedPreferences("device_settings", MODE_PRIVATE)
                .getString("settings_token", "") ?: ""
        }

        @JavascriptInterface
        fun setManagerId(managerId: String) {
            Log.i(TAG, "setManagerId: $managerId")
            getSharedPreferences("device_settings", MODE_PRIVATE)
                .edit()
                .putString("manager_id", managerId)
                .apply()
        }

        @JavascriptInterface
        fun getManagerId(): String {
            return getSharedPreferences("device_settings", MODE_PRIVATE)
                .getString("manager_id", "") ?: ""
        }

        @JavascriptInterface
        fun isFingerprintAvailable(): Boolean {
            val biometricManager = BiometricManager.from(this@WebViewActivity)
            return biometricManager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
                    BiometricManager.BIOMETRIC_SUCCESS
        }

        @JavascriptInterface
        fun requestFingerprint() {
            runOnUiThread {
                showBiometricPrompt()
            }
        }

        @JavascriptInterface
        fun setMicMuted(muted: Boolean) {
            Log.i(TAG, "setMicMuted: $muted")
            val audioManager = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
            audioManager.isMicrophoneMute = muted
        }

        @JavascriptInterface
        fun requestScreenCapture() {
            Log.i(TAG, "requestScreenCapture")
            runOnUiThread {
                this@WebViewActivity.requestScreenCapture()
            }
        }

        @JavascriptInterface
        fun stopScreenCapture() {
            Log.i(TAG, "stopScreenCapture")
            runOnUiThread {
                this@WebViewActivity.stopScreenCapture()
            }
        }

        @JavascriptInterface
        fun isScreenCapturing(): Boolean {
            return ScreenCaptureService.bridgeServer?.connections?.isNotEmpty() == true
        }

        @JavascriptInterface
        fun getPhoneNumber(): String {
            return getPhoneNumberInternal()
        }

        @JavascriptInterface
        fun setCallSchedule(json: String) {
            Log.i(TAG, "setCallSchedule: $json")
            getSharedPreferences("call_settings", MODE_PRIVATE)
                .edit()
                .putString("schedule", json)
                .apply()
            // RoomWatcher が接続中ならスケジュールを即送信
            roomWatcher?.sendSchedule()
        }

        @JavascriptInterface
        fun getCallSchedule(): String {
            return getSharedPreferences("call_settings", MODE_PRIVATE)
                .getString("schedule", "") ?: ""
        }

        @JavascriptInterface
        fun getDeviceModel(): String {
            return android.os.Build.MODEL
        }

        @JavascriptInterface
        fun getAppVersion(): String {
            val info = packageManager.getPackageInfo(packageName, 0)
            val code = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                info.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                info.versionCode
            }
            return """{"versionCode":$code,"versionName":"${info.versionName}"}"""
        }

        /** デバイス設定タブの「更新」ボタン用。releases/latest の APK を DL・インストールする
         *  (OtaUpdateService の既定 DEFAULT_APK_URL)。download_url を渡さないので最新安定版。 */
        @JavascriptInterface
        fun checkForUpdate() {
            Log.i(TAG, "checkForUpdate: starting OTA to releases/latest")
            runOnUiThread {
                Toast.makeText(this@WebViewActivity, "最新版を確認・ダウンロードします...", Toast.LENGTH_SHORT).show()
                val intent = Intent(this@WebViewActivity, com.example.alcoholchecker.service.OtaUpdateService::class.java)
                startForegroundService(intent)
            }
        }

        /** デバイス設定タブが OTA 更新の最終結果 (成功/失敗/理由) を表示するために読む。
         *  UpdateStatusStore が書いた JSON をそのまま返す。未実施なら "{}"。 */
        @JavascriptInterface
        fun getLastUpdateResult(): String {
            return getSharedPreferences("device_settings", MODE_PRIVATE)
                .getString(com.example.alcoholchecker.service.UpdateStatusStore.KEY, null) ?: "{}"
        }

        /** デバイス設定タブ「診断ログを送信」用。provisioning.log の末尾と現在の device 状態を
         *  signaling worker (/device-log) に送る (observability で読める、WS 未接続の切り分け用)。 */
        @JavascriptInterface
        fun uploadDeviceLog() {
            Log.i(TAG, "uploadDeviceLog")
            Thread {
                try {
                    val prefs = getSharedPreferences("device_settings", MODE_PRIVATE)
                    val deviceId = prefs.getString("device_id", null) ?: "(none)"
                    val appVer = runCatching {
                        packageManager.getPackageInfo(packageName, 0).versionName
                    }.getOrNull() ?: "?"
                    // device_cred = device JWT mint 用 credential (auth_device_id + device_secret) の有無。
                    // false なら web claim → native の setDeviceCredential 受け渡しが未達
                    // (= register-fcm-token 403 / settings 401 の切り分け用、Refs rust-alc-api#480)。
                    val hasCred = !prefs.getString("auth_device_id", null).isNullOrEmpty() &&
                        !prefs.getString("device_secret", null).isNullOrEmpty()
                    val webVer = prefs.getString("web_app_version", null)?.take(12) ?: "?"
                    val lines = mutableListOf<String>()
                    lines.add("app=$appVer web=$webVer env=${EnvironmentStore.get(this@WebViewActivity)} device_id=$deviceId " +
                        "settings_token=${!prefs.getString("settings_token", null).isNullOrEmpty()} " +
                        "device_cred=$hasCred " +
                        "always_on=${prefs.getBoolean("always_on", true)} " +
                        "fcm_registered=${!prefs.getString("fcm_token_registered", null).isNullOrEmpty()} " +
                        "roomWatcher=${roomWatcher != null} wsConnected=${roomWatcher?.isConnected == true}")
                    val file = java.io.File(getExternalFilesDir(null), "provisioning.log")
                    if (file.exists()) {
                        file.readLines().takeLast(80).forEach { lines.add(it) }
                    }
                    val url = java.net.URI(SIGNALING_URL.trimEnd('/') + "/device-log").toURL()
                    val conn = url.openConnection() as java.net.HttpURLConnection
                    try {
                        conn.requestMethod = "POST"
                        conn.setRequestProperty("Content-Type", "application/json")
                        conn.doOutput = true
                        conn.connectTimeout = 8000
                        conn.readTimeout = 8000
                        val body = org.json.JSONObject().apply {
                            put("device_id", deviceId)
                            put("tag", "fileLog")
                            put("lines", org.json.JSONArray(lines))
                        }
                        conn.outputStream.use { it.write(body.toString().toByteArray()) }
                        Log.i(TAG, "uploadDeviceLog: HTTP ${conn.responseCode}")
                    } finally {
                        conn.disconnect()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "uploadDeviceLog failed: ${e.message}")
                }
            }.start()
        }

        @JavascriptInterface
        fun scanQrCode() {
            runOnUiThread {
                // 電話番号パーミッションを先に要求 (未許可の場合)
                val phonePerm = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU)
                    Manifest.permission.READ_PHONE_NUMBERS else Manifest.permission.READ_PHONE_STATE
                if (ContextCompat.checkSelfPermission(this@WebViewActivity, phonePerm) != PackageManager.PERMISSION_GRANTED) {
                    qrPendingAfterPhonePermission = true
                    phonePermissionForQrLauncher.launch(phonePerm)
                } else {
                    launchQrScanner()
                }
            }
        }

        /** QR で読んだ PC とペアリングする。結果は `bt-pair-result` で返す (ippoan/alc-app#1228) */
        @JavascriptInterface
        fun pairBluetooth(address: String?) {
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                btPairing.cancel()
                val normalized = BtPairing.normalizeAddress(address)
                if (normalized == null) {
                    emitBtPairResult(BtPairState.FAILED)
                } else {
                    startBtPairing(normalized)
                }
            }
        }

        @JavascriptInterface
        fun isDeviceOwner(): Boolean {
            val dpm = getSystemService(DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
            return dpm.isDeviceOwnerApp(packageName)
        }

        @JavascriptInterface
        fun getProvisioningInfo(): String {
            val prefs = getSharedPreferences("device_settings", MODE_PRIVATE)
            val deviceId = prefs.getString("device_id", null) ?: ""
            val isOwner = (getSystemService(DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager)
                .isDeviceOwnerApp(packageName)
            return """{"device_id":"$deviceId","is_device_owner":$isOwner}"""
        }
    }

    private fun showBiometricPrompt() {
        val executor = ContextCompat.getMainExecutor(this)
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                Log.i(TAG, "Biometric auth succeeded")
                binding.webView.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('fingerprint-result', { detail: { success: true } }))",
                    null
                )
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                Log.w(TAG, "Biometric auth error: $errorCode $errString")
                binding.webView.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('fingerprint-result', { detail: { success: false, error: '${errString.toString().replace("'", "\\'")}' } }))",
                    null
                )
            }

            override fun onAuthenticationFailed() {
                Log.w(TAG, "Biometric auth failed")
                // 指が一致しなかった場合。ダイアログはまだ表示中なのでイベントは送らない
            }
        }

        val prompt = BiometricPrompt(this, executor, callback)
        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle("指紋認証")
            .setSubtitle("指紋で本人確認を行います")
            .setNegativeButtonText("キャンセル")
            .build()
        prompt.authenticate(promptInfo)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        WebView.setWebContentsDebuggingEnabled(true)
        val webView = binding.webView

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            // Google OAuth が WebView の UA ("wv") を拒否するため、Chrome UA に偽装
            userAgentString = userAgentString.replace("; wv", "")
        }

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.addJavascriptInterface(AndroidBridge(), "Android")

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                request ?: return
                val requestedResources = request.resources
                val androidPermissions = mutableListOf<String>()

                for (resource in requestedResources) {
                    when (resource) {
                        PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                            androidPermissions.add(Manifest.permission.CAMERA)
                        }
                        PermissionRequest.RESOURCE_AUDIO_CAPTURE -> {
                            androidPermissions.add(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                }

                if (androidPermissions.isEmpty()) {
                    request.grant(requestedResources)
                    return
                }

                val allGranted = androidPermissions.all {
                    ContextCompat.checkSelfPermission(this@WebViewActivity, it) ==
                            PackageManager.PERMISSION_GRANTED
                }

                if (allGranted) {
                    request.grant(requestedResources)
                } else {
                    pendingPermissionRequest = request
                    cameraPermissionLauncher.launch(androidPermissions.toTypedArray())
                }
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                callback?.invoke(origin, true, true)
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = filePathCallback
                fileChooserLauncher.launch("*/*")
                return true
            }
        }
    }

    private fun setupSwipeRefresh() {
        binding.swipeRefresh.setOnRefreshListener {
            binding.webView.reload()
        }
        binding.webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                binding.swipeRefresh.isRefreshing = false
                injectGetDisplayMediaOverride(view)
                pendingLocalStorage?.let { data ->
                    val js = data.entries.joinToString(";") {
                        "localStorage.setItem('${it.key}','${it.value}')"
                    }
                    view?.evaluateJavascript("$js;location.reload();", null)
                    pendingLocalStorage = null
                    fileLog("localStorage injected in onPageFinished: ${data.keys}")
                }
            }
        }
    }

    private fun injectGetDisplayMediaOverride(webView: WebView?) {
        webView?.evaluateJavascript("""
            (function() {
                if (window.__gdmOverridden) return;
                window.__gdmOverridden = true;

                navigator.mediaDevices.getDisplayMedia = function(constraints) {
                    return new Promise(function(resolve, reject) {
                        console.log('[Android] getDisplayMedia called');
                        function onResult(e) {
                            window.removeEventListener('screen-capture-result', onResult);
                            console.log('[Android] screen-capture-result:', e.detail);
                            if (!e.detail.success) {
                                reject(new DOMException('Permission denied', 'NotAllowedError'));
                                return;
                            }
                            var ws = new WebSocket('ws://127.0.0.1:8783');
                            var canvas = document.createElement('canvas');
                            var ctx = canvas.getContext('2d');
                            var stream = null;
                            var settled = false;

                            ws.binaryType = 'arraybuffer';

                            function handleFrame(arrayBuf) {
                                var blob = new Blob([arrayBuf], {type: 'image/jpeg'});
                                var url = URL.createObjectURL(blob);
                                var img = new Image();
                                img.onload = function() {
                                    URL.revokeObjectURL(url);
                                    if (canvas.width !== img.width) canvas.width = img.width;
                                    if (canvas.height !== img.height) canvas.height = img.height;
                                    ctx.drawImage(img, 0, 0);
                                    if (!settled) {
                                        stream = canvas.captureStream(15);
                                        var videoTrack = stream.getVideoTracks()[0];
                                        if (videoTrack) {
                                            var origStop = videoTrack.stop.bind(videoTrack);
                                            videoTrack.stop = function() {
                                                origStop();
                                                try { ws.send(JSON.stringify({command:'stop'})); } catch(ex) {}
                                                try { ws.close(); } catch(ex) {}
                                                if (window.Android) window.Android.stopScreenCapture();
                                            };
                                        }
                                        settled = true;
                                        console.log('[Android] screen stream ready:', canvas.width, 'x', canvas.height);
                                        resolve(stream);
                                    }
                                };
                                img.onerror = function() { URL.revokeObjectURL(url); };
                                img.src = url;
                            }

                            ws.onmessage = function(event) {
                                if (event.data instanceof ArrayBuffer) {
                                    handleFrame(event.data);
                                } else if (typeof event.data === 'string') {
                                    try {
                                        var msg = JSON.parse(event.data);
                                        console.log('[Android] ws msg:', msg.type);
                                        if (msg.type === 'stopped' && stream) {
                                            stream.getTracks().forEach(function(t) { t.stop(); });
                                        }
                                    } catch(ex) {}
                                }
                            };

                            ws.onerror = function(err) {
                                console.error('[Android] ws error', err);
                                if (!settled) reject(new DOMException('Screen capture failed', 'NotAllowedError'));
                            };

                            ws.onclose = function() {
                                console.log('[Android] ws closed, settled:', settled);
                                if (!settled) reject(new DOMException('Screen capture failed', 'NotAllowedError'));
                            };
                        }

                        window.addEventListener('screen-capture-result', onResult);
                        window.Android.requestScreenCapture();
                    });
                };

                console.log('[Android] getDisplayMedia override installed');
            })();
        """.trimIndent(), null)
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.webView.canGoBack()) {
                    binding.webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }
}

/** WebSocket サーバーを安全に起動（ポート競合時はリトライ） */
private fun WebSocketServer.startSafe(tag: String, name: String, maxRetries: Int = 3) {
    for (i in 0 until maxRetries) {
        try {
            start()
            return
        } catch (e: Exception) {
            Log.w(tag, "$name bridge server start attempt ${i + 1} failed: ${e.message}")
            if (i < maxRetries - 1) {
                Thread.sleep(1000)
            }
        }
    }
    Log.e(tag, "$name bridge server failed to start after $maxRetries attempts")
}
