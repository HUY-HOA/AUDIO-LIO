package com.audio.lio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.audio.JavaAudioDeviceModule
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AudioCallService : Service() {

    companion object {
        const val ACTION_CREATE = "com.audio.lio.CREATE_ROOM"
        const val ACTION_JOIN = "com.audio.lio.JOIN_ROOM"
        const val ACTION_STOP = "com.audio.lio.STOP_CALL"
        const val ACTION_TOGGLE_MIC = "com.audio.lio.TOGGLE_MIC"
        const val ACTION_TOGGLE_SPEAKER = "com.audio.lio.TOGGLE_SPEAKER"
        const val ACTION_RESTART_ICE = "com.audio.lio.RESTART_ICE"
        const val EXTRA_ROOM_CODE = "room_code"
        const val BROADCAST_EVENT = "com.audio.lio.CALL_EVENT"
        const val EXTRA_STATUS = "status"
        const val EXTRA_CODE = "room_code"

        private const val TAG = "LIO-AUDIO"
        private const val CHANNEL_ID = "lio_audio_call"
        private const val NOTIFICATION_ID = 4102
        private const val PREFS = "lio_audio_state"
        private const val PREF_STATUS = "status"
        private const val PREF_CODE = "room_code"
        private const val JSON_MEDIA_TYPE = "application/json; charset=utf-8"
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val inviteExecutor = Executors.newSingleThreadExecutor()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private var signalingSocket: WebSocket? = null
    private var peerFactory: PeerConnectionFactory? = null
    private var audioModule: JavaAudioDeviceModule? = null
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var peerConnection: PeerConnection? = null
    private var iceServers: List<PeerConnection.IceServer> = emptyList()
    private val pendingRemoteCandidates = mutableListOf<IceCandidate>()
    private var remoteDescriptionReady = false
    private var stopped = false
    private var microphoneMuted = false
    private var speakerphoneEnabled = true
    private var iceRestartAttempted = false
    private var audioManager: AudioManager? = null
    private var callWakeLock: PowerManager.WakeLock? = null
    private var currentRoomCode: String? = null
    private var roomRole: String? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: return START_NOT_STICKY
        when (action) {
            ACTION_STOP -> {
                executor.execute { finishCall("Đã ngắt kết nối", true) }
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_MIC -> {
                executor.execute { toggleMicrophone() }
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_SPEAKER -> {
                executor.execute { toggleSpeakerphone() }
                return START_NOT_STICKY
            }
            ACTION_RESTART_ICE -> {
                executor.execute { restartIceNegotiation() }
                return START_NOT_STICKY
            }
            ACTION_CREATE, ACTION_JOIN -> {
                try {
                    startForegroundCompat()
                    acquireCallWakeLock()
                } catch (error: SecurityException) {
                    emitStatus("Android chưa cấp quyền micro hoặc không cho phép chạy âm thanh nền.")
                    stopSelf()
                    return START_NOT_STICKY
                }

                stopped = false
                if (action == ACTION_CREATE) {
                    executor.execute { createRoomAndConnect() }
                } else {
                    val code = intent.getStringExtra(EXTRA_ROOM_CODE).orEmpty().trim().lowercase()
                    executor.execute { connectToRoom(code) }
                }
            }
            else -> return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    private fun createRoomAndConnect() {
        if (signalingSocket != null) {
            emitStatus("Đang có phiên kết nối. Hãy ngắt phiên hiện tại trước.")
            return
        }
        emitStatus("Đang tạo mã kết nối…")
        try {
            val request = Request.Builder()
                .url("${SignalingConfig.BASE_URL}/v1/rooms")
                .post("{}".toRequestBody(JSON_MEDIA_TYPE.toMediaType()))
                .build()

            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IOException("Máy chủ tạo phòng trả về HTTP ${response.code}: ${body.take(160)}")
                }
                val json = JSONObject(body)
                val code = json.optString("roomCode")
                if (!code.matches(Regex(SignalingConfig.ROOM_CODE_PATTERN))) {
                    throw IOException("Máy chủ trả về mã ghép nối không hợp lệ.")
                }
                currentRoomCode = code
                saveRoomCode(code)
                emitStatus("Đã tạo mã. Đang mở kết nối…", code)
                openSignalingSocket(code)
                inviteExecutor.execute {
                    val inviteStatus = DevicePairingClient.sendInviteBlocking(applicationContext, code)
                    if (inviteStatus != null) {
                        executor.execute {
                            if (!stopped && currentRoomCode == code) {
                                emitStatus("Đã tạo mã. " + inviteStatus, code)
                            }
                        }
                    }
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "Unable to create room", error)
            finishCall("Không tạo được phòng: ${error.message ?: "lỗi mạng"}", false)
        }
    }

    private fun connectToRoom(code: String) {
        if (signalingSocket != null) {
            emitStatus("Đang có phiên kết nối. Hãy ngắt phiên hiện tại trước.")
            return
        }
        if (!code.matches(Regex(SignalingConfig.ROOM_CODE_PATTERN))) {
            finishCall("Mã ghép nối không hợp lệ. Cần đủ 64 ký tự hex.", false)
            return
        }
        currentRoomCode = code
        saveRoomCode(code)
        emitStatus("Đang kết nối tới thiết bị chủ…", code)
        openSignalingSocket(code)
    }

    private fun openSignalingSocket(code: String) {
        val request = Request.Builder()
            .url("${SignalingConfig.WEB_SOCKET_BASE_URL}/v1/rooms/$code/connect")
            .build()

        signalingSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                emitStatus("Đã kết nối máy chủ ghép nối. Đang chờ thiết bị còn lại…", code)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                executor.execute { handleSignalPacket(text) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.e(TAG, "Signaling WebSocket failed", t)
                executor.execute {
                    signalingSocket = null
                    if (peerConnection == null) {
                        finishCall("Không kết nối được máy chủ ghép nối: ${t.message ?: "lỗi mạng"}", false)
                    } else {
                        emitStatus("Kênh báo hiệu bị mất. Âm thanh P2P có thể vẫn hoạt động; hãy kiểm tra lại mạng.", code)
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                executor.execute {
                    signalingSocket = null
                    if (!stopped) {
                        if (peerConnection == null) finishCall("Kênh ghép nối đã đóng: $reason", false)
                        else emitStatus("Kênh báo hiệu đã đóng; phiên P2P đang được giữ nếu còn kết nối.", currentRoomCode)
                    }
                }
            }
        })
    }

    private fun handleSignalPacket(text: String) {
        val packet = try {
            JSONObject(text)
        } catch (error: Exception) {
            Log.w(TAG, "Ignoring invalid signalling packet", error)
            return
        }

        when (packet.optString("type")) {
            "ready" -> {
                roomRole = packet.optString("role")
                iceServers = parseIceServers(packet.optJSONArray("iceServers"))
                initializePeerConnection()
                if (roomRole == "offerer") {
                    emitStatus("Đã tạo phòng. Đang chờ thiết bị còn lại tham gia…", currentRoomCode)
                } else {
                    emitStatus("Đã ghép nối. Đang chờ tín hiệu âm thanh…", currentRoomCode)
                }
            }
            "peer_joined" -> {
                if (roomRole == "offerer" && peerConnection != null) {
                    emitStatus("Thiết bị còn lại đã tham gia. Đang bắt tay WebRTC…", currentRoomCode)
                    createOffer()
                }
            }
            "offer" -> {
                val data = packet.optJSONObject("data") ?: return
                acceptRemoteDescription(SessionDescription.Type.OFFER, data.optString("sdp"))
            }
            "answer" -> {
                val data = packet.optJSONObject("data") ?: return
                acceptRemoteDescription(SessionDescription.Type.ANSWER, data.optString("sdp"))
            }
            "ice" -> {
                val data = packet.optJSONObject("data") ?: return
                val candidateText = data.optString("candidate")
                val mid = data.optString("sdpMid").takeIf { it.isNotBlank() }
                val line = data.optInt("sdpMLineIndex", 0)
                if (candidateText.isNotBlank()) {
                    val candidate = IceCandidate(mid, line, candidateText)
                    if (remoteDescriptionReady) {
                        peerConnection?.addIceCandidate(candidate)
                    } else {
                        pendingRemoteCandidates.add(candidate)
                    }
                }
            }
            "hangup", "peer_left" -> finishCall("Thiết bị bên kia đã ngắt kết nối", false)
        }
    }

    private fun parseIceServers(items: org.json.JSONArray?): List<PeerConnection.IceServer> {
        if (items == null) return emptyList()
        val result = mutableListOf<PeerConnection.IceServer>()
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            val urls = mutableListOf<String>()
            val urlArray = item.optJSONArray("urls")
            if (urlArray != null) {
                for (urlIndex in 0 until urlArray.length()) {
                    val url = urlArray.optString(urlIndex).trim()
                    if (url.startsWith("stun:", true) || url.startsWith("turn:", true) || url.startsWith("turns:", true)) {
                        urls.add(url)
                    }
                }
            } else {
                val url = item.optString("urls").trim()
                if (url.startsWith("stun:", true) || url.startsWith("turn:", true) || url.startsWith("turns:", true)) {
                    urls.add(url)
                }
            }
            val username = item.optString("username")
            val credential = item.optString("credential")
            for (url in urls) {
                val builder = PeerConnection.IceServer.builder(url)
                if (username.isNotBlank()) builder.setUsername(username)
                if (credential.isNotBlank()) builder.setPassword(credential)
                result.add(builder.createIceServer())
            }
        }
        return result
    }
    private fun initializePeerConnection() {
        if (peerConnection != null) return
        try {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(applicationContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )

            audioModule = JavaAudioDeviceModule.builder(applicationContext)
                .setUseHardwareAcousticEchoCanceler(true)
                .setUseHardwareNoiseSuppressor(true)
                .createAudioDeviceModule()

            peerFactory = PeerConnectionFactory.builder()
                .setAudioDeviceModule(audioModule)
                .createPeerConnectionFactory()

            if (iceServers.isEmpty()) {
                iceServers = listOf(
                    PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer()
                )
            }
            val configuration = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            }

            peerConnection = peerFactory?.createPeerConnection(configuration, object : PeerConnection.Observer {
                override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit

                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                    executor.execute {
                        when (state) {
                            PeerConnection.IceConnectionState.CONNECTED,
                            PeerConnection.IceConnectionState.COMPLETED -> {
                                iceRestartAttempted = false
                                configureAudioRoute()
                                emitStatus("Đã kết nối âm thanh trực tiếp P2P", currentRoomCode)
                                updateNotification("Đang truyền âm thanh trực tiếp")
                            }
                            PeerConnection.IceConnectionState.DISCONNECTED ->
                                emitStatus("Kết nối mạng bị gián đoạn. Đang chờ khôi phục…", currentRoomCode)
                            PeerConnection.IceConnectionState.FAILED -> {
                                if (roomRole == "offerer" && !iceRestartAttempted) {
                                    iceRestartAttempted = true
                                    emitStatus("Đường truyền bị lỗi. Đang thử khởi tạo lại ICE…", currentRoomCode)
                                    createOffer(iceRestart = true)
                                } else {
                                    emitStatus("Không tìm được đường truyền P2P. Mạng này có thể cần TURN hoặc đổi mạng.", currentRoomCode)
                                }
                            }
                            PeerConnection.IceConnectionState.CLOSED ->
                                emitStatus("Kết nối âm thanh đã đóng")
                            else -> Unit
                        }
                    }
                }

                override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit

                override fun onIceCandidate(candidate: IceCandidate) {
                    executor.execute {
                        val data = JSONObject()
                            .put("sdpMid", candidate.sdpMid)
                            .put("sdpMLineIndex", candidate.sdpMLineIndex)
                            .put("candidate", candidate.sdp)
                        sendSignal("ice", data)
                    }
                }

                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
                override fun onAddStream(stream: org.webrtc.MediaStream) = Unit
                override fun onRemoveStream(stream: org.webrtc.MediaStream) = Unit
                override fun onDataChannel(channel: DataChannel) = Unit
                override fun onRenegotiationNeeded() = Unit
                override fun onAddTrack(receiver: RtpReceiver, mediaStreams: Array<out org.webrtc.MediaStream>) = Unit
                override fun onTrack(transceiver: RtpTransceiver) = Unit
            }) ?: throw IllegalStateException("Không khởi tạo được PeerConnection.")

            audioSource = peerFactory?.createAudioSource(MediaConstraints())
                ?: throw IllegalStateException("Không khởi tạo được nguồn âm thanh.")
            localAudioTrack = peerFactory?.createAudioTrack("LIO-AUDIO-MIC", audioSource)
                ?: throw IllegalStateException("Không tạo được audio track.")
            localAudioTrack?.setEnabled(true)
            peerConnection?.addTrack(localAudioTrack, listOf("LIO-AUDIO-STREAM"))
            configureAudioRoute()
        } catch (error: Exception) {
            Log.e(TAG, "WebRTC initialization failed", error)
            emitStatus("Không khởi tạo được WebRTC: ${error.message}")
            finishCall("Không thể khởi tạo WebRTC", true)
        }
    }

    private fun createOffer(iceRestart: Boolean = false) {
        val peer = peerConnection ?: return
        val constraints = MediaConstraints()
        if (iceRestart) constraints.mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
        peer.createOffer(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) {
                peer.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        executor.execute {
                            sendDescription("offer", description)
                            emitStatus("Đang thương lượng kết nối âm thanh…", currentRoomCode)
                        }
                    }
                    override fun onSetFailure(error: String) = emitStatus("Lỗi đặt SDP cục bộ: $error")
                    override fun onCreateSuccess(description: SessionDescription) = Unit
                    override fun onCreateFailure(error: String) = Unit
                }, description)
            }
            override fun onSetSuccess() = Unit
            override fun onCreateFailure(error: String) {
                emitStatus("Không tạo được offer WebRTC: $error")
            }
            override fun onSetFailure(error: String) = Unit
        }, constraints)
    }

    private fun createAnswer() {
        val peer = peerConnection ?: return
        peer.createAnswer(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) {
                peer.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        executor.execute {
                            sendDescription("answer", description)
                            emitStatus("Đang hoàn tất kết nối âm thanh…", currentRoomCode)
                        }
                    }
                    override fun onSetFailure(error: String) = emitStatus("Lỗi đặt SDP cục bộ: $error")
                    override fun onCreateSuccess(description: SessionDescription) = Unit
                    override fun onCreateFailure(error: String) = Unit
                }, description)
            }
            override fun onSetSuccess() = Unit
            override fun onCreateFailure(error: String) {
                emitStatus("Không tạo được answer WebRTC: $error")
            }
            override fun onSetFailure(error: String) = Unit
        }, MediaConstraints())
    }

    private fun acceptRemoteDescription(type: SessionDescription.Type, sdp: String) {
        if (sdp.isBlank()) {
            emitStatus("Nhận SDP rỗng từ thiết bị bên kia.")
            return
        }
        val peer = peerConnection ?: run {
            emitStatus("PeerConnection chưa sẵn sàng.")
            return
        }
        remoteDescriptionReady = false
        peer.setRemoteDescription(object : SdpObserver {
            override fun onSetSuccess() {
                executor.execute {
                    remoteDescriptionReady = true
                    pendingRemoteCandidates.toList().forEach { peer.addIceCandidate(it) }
                    pendingRemoteCandidates.clear()
                    if (type == SessionDescription.Type.OFFER) createAnswer()
                    else emitStatus("Đã nhận phản hồi. Đang kết nối âm thanh…", currentRoomCode)
                }
            }
            override fun onSetFailure(error: String) {
                emitStatus("Không chấp nhận được SDP từ thiết bị bên kia: $error")
            }
            override fun onCreateSuccess(description: SessionDescription) = Unit
            override fun onCreateFailure(error: String) = Unit
        }, SessionDescription(type, sdp))
    }

    private fun sendDescription(type: String, description: SessionDescription) {
        val data = JSONObject()
            .put("type", description.type.name.lowercase())
            .put("sdp", description.description)
        sendSignal(type, data)
    }

    private fun sendSignal(type: String, data: JSONObject): Boolean {
        val socket = signalingSocket ?: return false
        return socket.send(JSONObject().put("type", type).put("data", data).toString())
    }

    private fun toggleMicrophone() {
        val track = localAudioTrack
        if (track == null) {
            if (signalingSocket == null) finishCall("Chưa có cuộc gọi để điều khiển micro.", false)
            else emitStatus("Cuộc gọi đang khởi tạo; micro chưa sẵn sàng.", currentRoomCode)
            return
        }
        microphoneMuted = !microphoneMuted
        track.setEnabled(!microphoneMuted)
        emitStatus(if (microphoneMuted) "Đã tắt micro. Âm thanh bên kia vẫn được phát." else "Đã bật micro.", currentRoomCode)
        updateNotification(if (microphoneMuted) "Micro đang tắt" else "Micro đang bật")
    }

    private fun toggleSpeakerphone() {
        if (peerConnection == null) {
            if (signalingSocket == null) finishCall("Chưa có cuộc gọi để đổi đầu ra âm thanh.", false)
            else emitStatus("Cuộc gọi đang khởi tạo; đầu ra âm thanh chưa sẵn sàng.", currentRoomCode)
            return
        }
        speakerphoneEnabled = !speakerphoneEnabled
        configureAudioRoute()
        emitStatus(if (speakerphoneEnabled) "Đang phát âm thanh qua loa ngoài." else "Đang phát âm thanh qua tai nghe.", currentRoomCode)
    }

    private fun restartIceNegotiation() {
        if (peerConnection == null || signalingSocket == null) {
            if (peerConnection == null && signalingSocket == null) finishCall("Chưa có kết nối WebRTC để khôi phục.", false)
            else emitStatus("Chưa có đủ kết nối báo hiệu để khôi phục ICE.", currentRoomCode)
            return
        }
        if (roomRole != "offerer") {
            emitStatus("Điện thoại còn lại đang giữ vai trò khởi tạo; hãy yêu cầu thiết bị đó thử lại.")
            return
        }
        iceRestartAttempted = true
        peerConnection?.restartIce()
        createOffer(iceRestart = true)
        emitStatus("Đang gửi yêu cầu khôi phục ICE…", currentRoomCode)
    }

    private fun acquireCallWakeLock() {
        runCatching {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = callWakeLock ?: powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "LIO-AUDIO:ActiveCall"
            ).also { callWakeLock = it }
            if (!wakeLock.isHeld) {
                // Bound the lock as a safeguard; normal call teardown releases it earlier.
                wakeLock.acquire(TimeUnit.HOURS.toMillis(4))
            }
        }.onFailure { Log.w(TAG, "Could not acquire call wake lock", it) }
    }

    private fun releaseCallWakeLock() {
        runCatching {
            callWakeLock?.let { if (it.isHeld) it.release() }
        }.onFailure { Log.w(TAG, "Could not release call wake lock", it) }
    }

    private fun configureAudioRoute() {
        runCatching {
            audioManager?.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            audioManager?.isSpeakerphoneOn = speakerphoneEnabled
        }.onFailure { Log.w(TAG, "Could not configure audio route", it) }
    }

    private fun finishCall(message: String, notifyPeer: Boolean) {
        if (stopped && peerConnection == null && signalingSocket == null) {
            emitStatus(message)
            return
        }
        stopped = true
        if (notifyPeer) sendSignal("hangup", JSONObject())
        runCatching { signalingSocket?.close(1000, "Call ended") }
        signalingSocket = null

        runCatching { peerConnection?.close() }
        runCatching { peerConnection?.dispose() }
        peerConnection = null
        runCatching { localAudioTrack?.dispose() }
        localAudioTrack = null
        runCatching { audioSource?.dispose() }
        audioSource = null
        runCatching { peerFactory?.dispose() }
        peerFactory = null
        runCatching { audioModule?.release() }
        audioModule = null

        remoteDescriptionReady = false
        pendingRemoteCandidates.clear()
        microphoneMuted = false
        speakerphoneEnabled = true
        iceRestartAttempted = false
        currentRoomCode = null
        roomRole = null
        iceServers = emptyList()
        runCatching {
            @Suppress("DEPRECATION")
            audioManager?.isSpeakerphoneOn = false
            audioManager?.mode = AudioManager.MODE_NORMAL
        }

        releaseCallWakeLock()
        emitStatus(message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun emitStatus(status: String, code: String? = currentRoomCode) {
        getSharedPreferences("lio_audio_state", MODE_PRIVATE).edit()
            .putString("status", status)
            .putString("room_code", code.orEmpty())
            .apply()

        val broadcast = Intent(BROADCAST_EVENT).setPackage(packageName)
            .putExtra(EXTRA_STATUS, status)
            .putExtra(EXTRA_CODE, code.orEmpty())
        sendBroadcast(broadcast)
        updateNotification(status)
    }

    private fun saveRoomCode(code: String) {
        getSharedPreferences("lio_audio_state", MODE_PRIVATE).edit()
            .putString("room_code", code)
            .apply()
    }

    private fun startForegroundCompat() {
        val notification = buildNotification("Đang khởi tạo kết nối")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Kết nối âm thanh",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Hiển thị trạng thái phiên âm thanh LIO-AUDIO"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, AudioCallService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val micIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, AudioCallService::class.java).setAction(ACTION_TOGGLE_MIC),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder: Notification.Builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_audio_notification)
            .setContentTitle("LIO-AUDIO")
            .setContentText(text.take(120))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_CALL)
            .addAction(Notification.Action.Builder(null, if (microphoneMuted) "Bật micro" else "Tắt micro", micIntent).build())
            .addAction(Notification.Action.Builder(null, "Ngắt kết nối", stopIntent).build())
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onDestroy() {
        // Tear down synchronously without posting UI notifications from a destroyed service.
        runCatching { signalingSocket?.cancel() }
        signalingSocket = null
        runCatching { peerConnection?.close() }
        runCatching { peerConnection?.dispose() }
        peerConnection = null
        runCatching { localAudioTrack?.dispose() }
        localAudioTrack = null
        runCatching { audioSource?.dispose() }
        audioSource = null
        runCatching { peerFactory?.dispose() }
        peerFactory = null
        runCatching { audioModule?.release() }
        audioModule = null
        runCatching {
            @Suppress("DEPRECATION")
            audioManager?.isSpeakerphoneOn = false
            audioManager?.mode = AudioManager.MODE_NORMAL
        }
        releaseCallWakeLock()
        inviteExecutor.shutdownNow()
        executor.shutdownNow()
        httpClient.dispatcher.executorService.shutdown()
        super.onDestroy()
    }
}
