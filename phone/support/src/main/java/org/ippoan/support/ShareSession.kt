package org.ippoan.support

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONException
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.math.max

/**
 * 1 回の共有。alc-app の画面共有の「送る側」(`useWebRtc('device', {chat: true})`) と同じ動きをする:
 * システム管理者向けの部屋 (`screen-sys-…`) に入り、見る側が来たらこちらから申し込む。操作は id 固定の
 * データチャネル `chat` で届く。見る側が開き直したら接続ごと作り直す。
 *
 * すべてメインスレッドで動かし、別スレッドの callback は [post] で戻す。
 */
class ShareSession(
    private val context: Context,
    permission: Intent,
    private val listener: Listener,
) {
    interface Listener {
        fun onViewer(connected: Boolean)
        fun onCommand(command: RemoteCommand)

        /** 終わった。[reason] は本人に見せる文 (null = 理由を出すまでもない) */
        fun onEnd(reason: String?)

        /** 見る側に知らせる、この携帯の今 */
        fun phoneInfo(): JSONObject
    }

    private companion object {
        const val TAG = "ShareSession"
        const val SIGNALING_URL = "wss://alc-signaling.ippoan.org"
        const val CHAT_ID = 1
        const val PING_MS = 30_000L
        const val RETRY_MS = 3_000L

        /** 送る映像の長い辺と 1 秒の枚数。携帯の回線でも文字が読める程度 */
        const val LONG_EDGE = 1280
        const val FPS = 10
        const val MAX_BPS = 1_500_000
    }

    private val main = Handler(Looper.getMainLooper())
    private val room = "screen-sys-${UUID.randomUUID()}"
    private var closed = false

    private val egl = EglBase.create()
    private val factory: PeerConnectionFactory
    private val textures = SurfaceTextureHelper.create("capture", egl.eglBaseContext)
    private val capturer = ScreenCapturerAndroid(permission, object : MediaProjection.Callback() {
        override fun onStop() = post { listener.onEnd(null) } // 本人が OS の側で止めた
    })
    private val track: VideoTrack
    private val source: org.webrtc.VideoSource

    private var socket: WebSocket? = null
    private var peer: PeerConnection? = null
    private var chat: DataChannel? = null
    private var viewerPresent = false

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions()
        )
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        source = factory.createVideoSource(true)
        track = factory.createVideoTrack("screen", source)
    }

    /** [width]・[height] は画面全体の大きさ */
    fun start(width: Int, height: Int) {
        capturer.initialize(textures, context, source.capturerObserver)
        val (w, h) = captureSize(width, height)
        capturer.startCapture(w, h, FPS)
        connect()
    }

    /** 携帯の向きが変わった */
    fun resize(width: Int, height: Int) {
        val (w, h) = captureSize(width, height)
        capturer.changeCaptureFormat(w, h, FPS)
    }

    private fun captureSize(width: Int, height: Int): Pair<Int, Int> {
        val scale = minOf(1f, LONG_EDGE.toFloat() / max(width, height))
        // 映像の符号化は偶数の大きさを求める
        return Pair((width * scale).toInt() and 1.inv(), (height * scale).toInt() and 1.inv())
    }

    fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        socket?.close(1000, null)
        dropPeer()
        try {
            capturer.stopCapture()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        capturer.dispose()
        track.dispose()
        source.dispose()
        textures.dispose()
        factory.dispose()
        egl.release()
    }

    private fun post(action: () -> Unit) {
        main.post { if (!closed) action() }
    }

    // --- 部屋 ---

    private fun connect() {
        thread {
            val token = try {
                Account.shareToken(context)
            } catch (e: Exception) { // 通信できない・応答の形が違う・Keystore の失敗
                Log.w(TAG, "鍵を取れない (${e.javaClass.simpleName})")
                post { main.postDelayed(::connect, RETRY_MS) }
                return@thread
            }
            post {
                if (token == null) listener.onEnd("この携帯の登録が取り消されています。キオスクの「携帯の登録」でもう一度登録してください")
                else open(token)
            }
        }
    }

    private fun open(token: String) {
        val request = Request.Builder().url("$SIGNALING_URL/room/$room?role=device&token=$token").build()
        socket = Account.http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = post {
                Log.i(TAG, "部屋に入った")
                ping(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) = post {
                if (webSocket === socket) onSignal(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(webSocket, "code=$code")

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                lost(webSocket, "${t.javaClass.simpleName} HTTP ${response?.code}")
        })
    }

    /** 回線の切り替わりなどで切れた。同じ部屋に入り直す */
    private fun lost(webSocket: WebSocket, reason: String) = post {
        if (webSocket !== socket) return@post
        Log.w(TAG, "部屋から切れた $reason")
        socket = null
        setViewer(false)
        main.postDelayed(::connect, RETRY_MS)
    }

    private fun ping(webSocket: WebSocket) {
        if (webSocket !== socket) return
        webSocket.send("""{"type":"ping"}""")
        main.postDelayed({ ping(webSocket) }, PING_MS)
    }

    private fun onSignal(text: String) {
        val json = try {
            JSONObject(text)
        } catch (e: JSONException) {
            return
        }
        when (json.optString("type")) {
            "peer_joined" -> {
                setViewer(true)
                offer()
            }
            "peer_left" -> setViewer(false)
            "sdp_answer" -> peer?.setRemoteDescription(
                Sdp("answer"), SessionDescription(SessionDescription.Type.ANSWER, json.optString("sdp"))
            )
            "ice_candidate" -> json.optJSONObject("candidate")?.let {
                peer?.addIceCandidate(
                    IceCandidate(it.optString("sdpMid"), it.optInt("sdpMLineIndex"), it.optString("candidate"))
                )
            }
            "end_share" -> listener.onEnd("管理者が共有を終了しました")
        }
    }

    private fun send(type: String, build: JSONObject.() -> Unit) {
        socket?.send(JSONObject().put("type", type).apply(build).toString())
    }

    private fun setViewer(present: Boolean) {
        if (viewerPresent == present) return
        viewerPresent = present
        if (!present) dropPeer()
        listener.onViewer(present)
    }

    // --- 映像と操作の接続 ---

    /** 接続を新しく作って申し込む。見る側は、別の接続からの申し込みを受けると自分の側も作り直す */
    private fun offer() {
        dropPeer()
        val config = PeerConnection.RTCConfiguration(
            listOf("stun:stun.l.google.com:19302", "stun:stun1.l.google.com:19302")
                .map { PeerConnection.IceServer.builder(it).createIceServer() }
        ).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
        val events = PeerEvents()
        val conn = factory.createPeerConnection(config, events) ?: return listener.onEnd("画面を送る準備ができませんでした")
        events.conn = conn
        peer = conn

        val sender = conn.addTransceiver(
            track, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
        ).sender
        sender.parameters = sender.parameters.apply {
            // 回線が細いときは、文字が読めるよう枚数の方を減らす
            degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            encodings.forEach { it.maxBitrateBps = MAX_BPS }
        }
        openChat(conn)

        conn.createOffer(object : Sdp("offer") {
            override fun onCreateSuccess(sdp: SessionDescription) = post {
                if (conn !== peer) return@post
                conn.setLocalDescription(Sdp("local"), sdp)
                send("sdp_offer") { put("sdp", sdp.description) }
            }
        }, MediaConstraints())
    }

    private fun openChat(conn: PeerConnection) {
        val channel = conn.createDataChannel("chat", DataChannel.Init().apply {
            negotiated = true
            id = CHAT_ID
        })
        chat = channel
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit
            override fun onStateChange() = post { if (channel === chat) sendPhoneInfo() }
            override fun onMessage(buffer: DataChannel.Buffer) {
                // buffer はこの関数の中でしか読めない
                val text = ByteArray(buffer.data.remaining()).also(buffer.data::get).toString(Charsets.UTF_8)
                post { if (channel === chat) RemoteCommand.parse(text)?.let(listener::onCommand) }
            }
        })
    }

    fun sendPhoneInfo() {
        val channel = chat?.takeIf { it.state() == DataChannel.State.OPEN } ?: return
        val message = JSONObject().put("type", "phone").put("phone", listener.phoneInfo()).toString()
        channel.send(DataChannel.Buffer(ByteBuffer.wrap(message.toByteArray()), false))
    }

    private fun dropPeer() {
        chat?.let {
            it.unregisterObserver()
            it.dispose()
        }
        chat = null
        peer?.dispose()
        peer = null
    }

    private inner class PeerEvents : PeerConnection.Observer {
        var conn: PeerConnection? = null

        override fun onIceCandidate(candidate: IceCandidate) = post {
            if (conn !== peer) return@post
            send("ice_candidate") {
                put("candidate", JSONObject().put("candidate", candidate.sdp)
                    .put("sdpMid", candidate.sdpMid).put("sdpMLineIndex", candidate.sdpMLineIndex))
            }
        }

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) = post {
            if (conn !== peer) return@post
            Log.i(TAG, "映像の接続 $state")
            val broken = state == PeerConnection.PeerConnectionState.FAILED ||
                state == PeerConnection.PeerConnectionState.DISCONNECTED
            // 見る側が部屋に居るのに切れたままなら、作り直す
            if (broken) main.postDelayed({
                if (conn === peer && viewerPresent &&
                    peer?.connectionState() != PeerConnection.PeerConnectionState.CONNECTED) offer()
            }, RETRY_MS)
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onDataChannel(channel: DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    private open class Sdp(private val step: String) : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) { Log.w(TAG, "$step を作れない: $error") }
        override fun onSetFailure(error: String?) { Log.w(TAG, "$step を使えない: $error") }
    }
}
