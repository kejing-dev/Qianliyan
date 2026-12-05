package io.embodit.jieyan.platform.net

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import io.embodit.jieyan.domain.Protocol
import io.embodit.jieyan.platform.JieyanLog
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.CandidatePairChangeEvent
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.YuvHelper
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import kotlin.math.log10

/**
 * The link to an expert on another network (design/cloud.md). The headset dials out to the cloud server
 * (`wss://<host>/signal`), opens a room and shows its 6-digit code; when an expert joins with the code the
 * two ends set up WebRTC — the picture as a video track, the voice as audio tracks, and the app's JSON
 * protocol (`domain/Protocol`) on the data channel `qly`. Media runs peer to peer when the networks allow
 * it and through the server's TURN relay otherwise.
 *
 * Towards the session this looks like [AssistServer]: the same [AssistServer.Listener] gets `onHello`
 * (link = `cloud`, the PIN is the room code), `onMessage`, `onExpertGone`, `onAudioLink`; [send] carries
 * the JSON. What differs: the picture goes in as raw frames ([sendFrame]) and is encoded here, and the
 * voice is WebRTC's own (its capture, echo canceller, jitter buffer) — the session's `VoiceEngine` stays
 * off for a cloud expert.
 *
 * The headset is the offerer. The page asks for an offer with `restart` whenever it has no working link
 * (first join, after a drop); every offer is a fresh `PeerConnection`.
 *
 * Threads: everything here runs on one worker thread ([io]); listener callbacks are posted to the main
 * thread; [sendFrame] is called on the camera thread and only touches the video source.
 */
class CloudLink(
    private val context: Context,
    /** `https://host` (or `http://…` for a local test server). */
    private val baseUrl: String,
    /** The key the server may ask of a host (`HOST_KEYS`); empty = none. */
    private val hostKey: String,
    private val listener: AssistServer.Listener,
    private val events: Events,
) {
    interface Events {
        /** The room changed: [status], and the code while [Status.READY]. Main thread. */
        fun onCloud(status: Status, code: String?)

        /** Levels 0..1 of the worker's microphone and of the expert's voice, ~10 per second during a call. Worker thread. */
        fun onCloudLevels(self: Float, remote: Float)
    }

    enum class Status { OFF, CONNECTING, READY, DOWN }

    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("jieyan-cloud").also { it.start() }
    private val io = Handler(thread.looper)
    private val http = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
    private val audio = context.getSystemService(AudioManager::class.java)

    private var running = false
    private var ws: WebSocket? = null
    private var resume: String? = null
    private var code: String? = null
    private var ice: List<PeerConnection.IceServer> = emptyList()
    private var noRetry = false

    /** The room was ended on purpose (session over): dial again at once for a new code. */
    private var renewing = false

    private var egl: EglBase? = null
    private var adm: JavaAudioDeviceModule? = null
    private var factory: PeerConnectionFactory? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null

    private var pc: PeerConnection? = null
    private var dc: DataChannel? = null
    private var remoteSet = false
    private val early = ArrayList<IceCandidate>()
    private var session: String? = null
    private var callMode = false
    private var previousMode = AudioManager.MODE_NORMAL

    /** The expert said hello on the data channel and was welcomed (read on the camera thread too). */
    @Volatile private var welcomed = false

    /** The peer connection is up (ICE + DTLS). */
    @Volatile private var connected = false

    /** Where frames go (set once the factory exists; read on the camera thread). */
    @Volatile private var frameSink: VideoSource? = null
    private var rgba: ByteBuffer? = null

    /** Debug: only TURN-relayed candidates (proves the relay path from the headset). */
    @Volatile var relayOnly = false

    /** `relay`, `direct`, or null without a link (for the log / dump). */
    @Volatile var route: String? = null
        private set

    @Volatile var micMuted = false
        set(value) {
            field = value
            io.post { audioTrack?.setEnabled(!value) }
        }

    /** True while a welcomed expert's link is up. */
    val linked: Boolean
        get() = welcomed && connected

    val host: String
        get() = baseUrl.substringAfter("://").trimEnd('/')

    fun start() = io.post {
        if (running) return@post
        running = true
        noRetry = false
        status(Status.CONNECTING)
        connect()
    }

    fun stop() = io.post {
        if (!running) return@post
        running = false
        io.removeCallbacksAndMessages(null)
        closePeer(notify = false)
        ws?.close(1000, "stop")
        ws = null
        code = null
        resume = null
        releaseFactory()
        status(Status.OFF)
    }

    /** Sends a JSON message to the expert (no-op without one). Any thread. */
    fun send(message: JSONObject) {
        if (!welcomed) return
        val text = message.toString()
        io.post { dcSend(text) }
    }

    /** One camera frame (`ARGB_8888`); encoded and sent while an expert is linked. Camera thread; the bitmap is only read. */
    fun sendFrame(bitmap: Bitmap, tsMs: Long) {
        val sink = frameSink ?: return
        if (!linked) return
        val w = bitmap.width
        val h = bitmap.height
        val src = rgba?.takeIf { it.capacity() == w * h * 4 } ?: ByteBuffer.allocateDirect(w * h * 4).also { rgba = it }
        src.rewind()
        bitmap.copyPixelsToBuffer(src)
        src.rewind()
        val i420 = JavaI420Buffer.allocate(w, h)
        // an ARGB_8888 bitmap is R, G, B, A in memory, which libyuv calls ABGR
        YuvHelper.ABGRToI420(src, w * 4, i420.dataY, i420.strideY, i420.dataU, i420.strideU, i420.dataV, i420.strideV, w, h)
        val frame = VideoFrame(i420, 0, tsMs * 1_000_000L)
        runCatching { sink.capturerObserver.onFrameCaptured(frame) }
        frame.release()
    }

    /** The session ended: the expert's link is closed and the room is replaced (a new code, like the new PIN). */
    fun dropExpert(reason: String) = io.post {
        if (!running) return@post
        val had = pc != null
        closePeer(notify = false)
        if (had) JieyanLog.i("CLOUD dropped reason=$reason")
        if (code != null && ws != null) {
            // `close` ends the room on the server, which closes this socket; onClosed dials again and gets a new room
            resume = null
            code = null
            renewing = true
            status(Status.CONNECTING)
            wsSend(JSONObject().put("t", "close"))
        }
    }

    /** Call audio mode (speaker route, echo canceller reference) for the length of a cloud call. Any thread. */
    fun setCall(on: Boolean) = io.post {
        if (on == callMode) return@post
        callMode = on
        if (on) {
            previousMode = audio.mode
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            val speaker = audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (speaker != null) runCatching { audio.setCommunicationDevice(speaker) }
            io.postDelayed(levelTick, LEVEL_TICK_MS)
        } else {
            io.removeCallbacks(levelTick)
            runCatching { audio.clearCommunicationDevice() }
            audio.mode = previousMode
        }
        JieyanLog.i("CLOUD call audio=${if (on) "on" else "off"} mode=${audio.mode}")
    }

    // ---------------------------------------------------------------------------------------
    // signalling
    // ---------------------------------------------------------------------------------------

    private fun connect() {
        if (!running || ws != null) return
        val url = baseUrl.trimEnd('/').replaceFirst("http", "ws") + "/signal"
        val request = runCatching { Request.Builder().url(url).build() }.getOrElse {
            JieyanLog.w("CLOUD bad url: $it")
            status(Status.DOWN)
            return
        }
        ws = http.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    io.post {
                        if (ws !== webSocket) return@post
                        wsSend(JSONObject().put("t", "host").apply { if (hostKey.isNotEmpty()) put("key", hostKey); resume?.let { put("resume", it) } })
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val m = runCatching { JSONObject(text) }.getOrNull() ?: return
                    io.post { if (ws === webSocket) onSignal(m) }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    // the server closed (e.g. the room was ended): answer the close, or OkHttp waits for a ping timeout
                    webSocket.close(1000, null)
                    io.post { onSocketGone(webSocket, "closing $code $reason") }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = io.post { onSocketGone(webSocket, "closed $code") }.let { }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = io.post { onSocketGone(webSocket, t.toString()) }.let { }
            },
        )
    }

    private fun onSocketGone(socket: WebSocket, why: String) {
        if (ws !== socket) return
        ws = null
        if (!running) return
        JieyanLog.i("CLOUD signal down: $why")
        // the media link does not need the socket; the room code is only good while the server knows us
        if (code == null || !linked) status(if (code == null) Status.CONNECTING else Status.DOWN)
        if (!noRetry) io.postDelayed({ connect() }, if (renewing) 200L else RETRY_MS)
        renewing = false
    }

    private fun wsSend(o: JSONObject) {
        ws?.send(o.toString())
    }

    private fun onSignal(m: JSONObject) {
        when (m.optString("t")) {
            "room" -> {
                code = m.optString("code")
                resume = m.optString("resume")
                ice = parseIce(m.optJSONArray("ice"))
                JieyanLog.i("CLOUD room ready ice=${ice.size} host=$host")
                status(Status.READY)
            }
            "reject" -> {
                val reason = m.optString("reason")
                JieyanLog.w("CLOUD rejected: $reason")
                noRetry = reason == "key"
                code = null
                status(Status.DOWN)
            }
            "ice" -> ice = parseIce(m.optJSONArray("ice"))
            "restart" -> makeOffer()
            "answer" -> {
                val p = pc ?: return
                p.setRemoteDescription(
                    object : Sdp("answer") {
                        override fun onSetSuccess() {
                            io.post {
                                if (pc !== p) return@post
                                remoteSet = true
                                for (c in early) p.addIceCandidate(c)
                                early.clear()
                            }
                        }
                    },
                    SessionDescription(SessionDescription.Type.ANSWER, m.optString("sdp")),
                )
            }
            "candidate" -> {
                val c = m.optJSONObject("candidate") ?: return
                val cand = IceCandidate(c.optString("sdpMid"), c.optInt("sdpMLineIndex", 0), c.optString("candidate"))
                // a candidate can overtake the answer: keep it until the answer is applied
                if (pc != null && remoteSet) pc?.addIceCandidate(cand) else early += cand
            }
        }
    }

    private fun parseIce(arr: JSONArray?): List<PeerConnection.IceServer> {
        if (arr == null) return emptyList()
        val out = ArrayList<PeerConnection.IceServer>()
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val urls = when (val u = s.opt("urls")) {
                is JSONArray -> (0 until u.length()).map { u.optString(it) }
                is String -> listOf(u)
                else -> emptyList()
            }.filter { it.isNotEmpty() }
            if (urls.isEmpty()) continue
            val b = PeerConnection.IceServer.builder(urls)
            if (s.has("username")) b.setUsername(s.optString("username")).setPassword(s.optString("credential"))
            out += b.createIceServer()
        }
        return out
    }

    // ---------------------------------------------------------------------------------------
    // WebRTC
    // ---------------------------------------------------------------------------------------

    private fun ensureFactory(): PeerConnectionFactory {
        factory?.let { return it }
        if (!initialized) {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions())
            initialized = true
        }
        val e = EglBase.create()
        egl = e
        val a =
            JavaAudioDeviceModule.builder(context.applicationContext)
                .setUseHardwareAcousticEchoCanceler(true)
                .setUseHardwareNoiseSuppressor(true)
                .createAudioDeviceModule()
        adm = a
        val f =
            PeerConnectionFactory.builder()
                .setAudioDeviceModule(a)
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(e.eglBaseContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(e.eglBaseContext))
                .createPeerConnectionFactory()
        factory = f
        val vs = f.createVideoSource(false)
        vs.capturerObserver.onCapturerStarted(true)
        videoSource = vs
        videoTrack = f.createVideoTrack("qly-video", vs)
        frameSink = vs
        return f
    }

    private fun releaseFactory() {
        frameSink = null
        runCatching { videoSource?.capturerObserver?.onCapturerStopped() }
        runCatching { videoTrack?.dispose() }
        runCatching { videoSource?.dispose() }
        runCatching { audioTrack?.dispose() }
        runCatching { audioSource?.dispose() }
        runCatching { factory?.dispose() }
        runCatching { adm?.release() }
        runCatching { egl?.release() }
        videoTrack = null; videoSource = null; audioTrack = null; audioSource = null; factory = null; adm = null; egl = null
        if (callMode) {
            callMode = false
            runCatching { audio.clearCommunicationDevice() }
            audio.mode = previousMode
        }
    }

    private val micGranted: Boolean
        get() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun makeOffer() {
        if (!running) return
        // the page starts over (a reload, a link that died on its side first): the old link goes, the session may resume
        closePeer(notify = true)
        val f = runCatching { ensureFactory() }.getOrElse {
            JieyanLog.e("CLOUD WebRTC init failed: $it", it)
            return
        }
        val cfg =
            PeerConnection.RTCConfiguration(ice).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                if (relayOnly) iceTransportsType = PeerConnection.IceTransportsType.RELAY
            }
        var mine: PeerConnection? = null
        val p =
            f.createPeerConnection(
                cfg,
                object : PeerConnection.Observer {
                    override fun onIceCandidate(c: IceCandidate) {
                        io.post {
                            if (pc !== mine) return@post
                            wsSend(JSONObject().put("t", "candidate").put("candidate", JSONObject().put("candidate", c.sdp).put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex)))
                        }
                    }

                    override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
                        io.post { if (pc === mine) onPeerState(state) }
                    }

                    override fun onSelectedCandidatePairChanged(event: CandidatePairChangeEvent) {
                        val relay = event.local.sdp.contains("typ relay") || event.remote.sdp.contains("typ relay")
                        route = if (relay) "relay" else "direct"
                        JieyanLog.i("CLOUD route=$route")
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
                },
            )
        if (p == null) {
            JieyanLog.e("CLOUD createPeerConnection returned null")
            return
        }
        mine = p
        pc = p
        remoteSet = false
        early.clear()

        videoTrack?.let { p.addTrack(it, listOf("qly")) }
        if (micGranted) {
            val src = audioSource ?: f.createAudioSource(MediaConstraints()).also { audioSource = it }
            val track = audioTrack ?: f.createAudioTrack("qly-audio", src).also { audioTrack = it }
            track.setEnabled(!micMuted)
            p.addTrack(track, listOf("qly"))
        } else {
            // no microphone permission: still hear the expert
            p.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY))
        }
        runCatching {
            // 15 fps of a workbench: 2.5 Mbit/s is plenty, and a ceiling keeps a relayed call's traffic bounded
            for (sender in p.senders) {
                if (sender.track()?.kind() != "video") continue
                val params = sender.parameters
                for (enc in params.encodings) { enc.maxBitrateBps = MAX_VIDEO_BPS; enc.maxFramerate = 15 }
                sender.parameters = params
            }
        }

        val channel = p.createDataChannel("qly", DataChannel.Init().apply { ordered = true })
        dc = channel
        channel.registerObserver(
            object : DataChannel.Observer {
                override fun onBufferedAmountChange(previous: Long) = Unit

                override fun onStateChange() {
                    io.post { if (dc === channel && channel.state() == DataChannel.State.CLOSED) peerGone("data channel closed") }
                }

                override fun onMessage(buffer: DataChannel.Buffer) {
                    if (buffer.binary) return
                    val bytes = ByteArray(buffer.data.remaining())
                    buffer.data.get(bytes)
                    val m = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return
                    io.post { if (dc === channel) onData(m) }
                }
            },
        )

        p.createOffer(
            object : Sdp("offer") {
                override fun onCreateSuccess(desc: SessionDescription) {
                    p.setLocalDescription(
                        object : Sdp("local") {
                            override fun onSetSuccess() {
                                io.post { if (pc === p) wsSend(JSONObject().put("t", "offer").put("sdp", desc.description)) }
                            }
                        },
                        desc,
                    )
                }
            },
            MediaConstraints(),
        )
        JieyanLog.i("CLOUD offer mic=$micGranted relayOnly=$relayOnly")
    }

    private fun onPeerState(state: PeerConnection.PeerConnectionState) {
        JieyanLog.i("CLOUD peer $state")
        when (state) {
            PeerConnection.PeerConnectionState.CONNECTED -> {
                io.removeCallbacks(disconnectedTooLong)
                connected = true
                if (welcomed) main.post { listener.onAudioLink(true) }
            }
            PeerConnection.PeerConnectionState.DISCONNECTED -> {
                io.removeCallbacks(disconnectedTooLong)
                io.postDelayed(disconnectedTooLong, DISCONNECT_GRACE_MS)
            }
            PeerConnection.PeerConnectionState.FAILED, PeerConnection.PeerConnectionState.CLOSED -> peerGone("peer $state")
            else -> Unit
        }
    }

    private val disconnectedTooLong = Runnable { if (pc != null && pc?.connectionState() != PeerConnection.PeerConnectionState.CONNECTED) peerGone("disconnected") }

    /** A JSON message on the data channel: `hello` first (the PIN gate is the session's), then the protocol. */
    private fun onData(m: JSONObject) {
        val channel = dc ?: return
        if (welcomed) {
            main.post { listener.onMessage(m) }
            return
        }
        if (m.optString("t") != "hello") return
        val pin = m.optString("pin")
        val wanted = m.optString("session").takeIf { it.isNotEmpty() }
        main.post {
            val result = listener.onHello(pin, wanted, "cloud")
            io.post {
                if (dc !== channel) return@post
                when (result) {
                    is AssistServer.HelloResult.Reject -> {
                        JieyanLog.i("CLOUD hello rejected reason=${result.reason}")
                        dcSend(Protocol.reject(result.reason).toString())
                    }
                    is AssistServer.HelloResult.Welcome -> {
                        session = result.session
                        welcomed = true
                        dcSend(result.welcome.toString())
                        result.state?.let { dcSend(it.toString()) }
                        JieyanLog.i("CLOUD welcome session=${result.session}")
                        if (connected) main.post { listener.onAudioLink(true) }
                    }
                }
            }
        }
    }

    private fun dcSend(text: String) {
        val channel = dc ?: return
        if (channel.state() != DataChannel.State.OPEN) return
        channel.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)), false))
    }

    private fun peerGone(why: String) {
        if (pc == null) return
        JieyanLog.i("CLOUD link gone: $why")
        closePeer(notify = true)
    }

    private fun closePeer(notify: Boolean) {
        io.removeCallbacks(disconnectedTooLong)
        val p = pc
        val channel = dc
        val had = welcomed
        val gone = session
        pc = null
        dc = null
        welcomed = false
        connected = false
        session = null
        route = null
        remoteSet = false
        early.clear()
        runCatching { channel?.unregisterObserver() }
        runCatching { channel?.close() }
        runCatching { channel?.dispose() }
        runCatching { p?.close() }
        runCatching { p?.dispose() }
        if (had && notify && gone != null) {
            main.post {
                listener.onAudioLink(false)
                listener.onExpertGone(gone)
            }
        }
    }

    /** Voice levels from the connection's own statistics (linear 0..1 there, mapped to the scale the strip uses). */
    private val levelTick =
        object : Runnable {
            override fun run() {
                if (!callMode) return
                val p = pc
                if (p != null && linked) {
                    p.getStats { report ->
                        var self = 0.0
                        var remote = 0.0
                        for (s in report.statsMap.values) {
                            val level = (s.members["audioLevel"] as? Number)?.toDouble() ?: continue
                            if (s.type == "media-source" && s.members["kind"] == "audio") self = level
                            if (s.type == "inbound-rtp" && s.members["kind"] == "audio") remote = level
                        }
                        events.onCloudLevels(scale(if (micMuted) 0.0 else self), scale(remote))
                    }
                } else {
                    events.onCloudLevels(0f, 0f)
                }
                io.postDelayed(this, LEVEL_TICK_MS)
            }
        }

    private fun scale(level: Double): Float = if (level <= 0.0) 0f else ((20 * log10(level) + 50) / 40).toFloat().coerceIn(0f, 1f)

    private fun status(s: Status) {
        val c = code
        main.post { events.onCloud(s, if (s == Status.READY) c else null) }
    }

    private open class Sdp(private val what: String) : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription) = Unit

        override fun onSetSuccess() = Unit

        override fun onCreateFailure(error: String) = JieyanLog.w("CLOUD sdp $what create failed: $error")

        override fun onSetFailure(error: String) = JieyanLog.w("CLOUD sdp $what set failed: $error")
    }

    companion object {
        private const val RETRY_MS = 3_000L
        private const val DISCONNECT_GRACE_MS = 4_000L
        private const val LEVEL_TICK_MS = 100L
        private const val MAX_VIDEO_BPS = 2_500_000

        @Volatile private var initialized = false
    }
}
