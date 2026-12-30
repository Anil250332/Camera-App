package com.remotestream.camera.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.location.Location
import android.net.Uri
import android.os.Build
import android.util.Log
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.remotestream.camera.CameraApp
import com.remotestream.camera.data.model.ConnectedViewerInfo
import com.remotestream.camera.data.model.SessionRequestEvent
import com.remotestream.camera.data.model.StreamState
import com.remotestream.camera.data.network.SocketSignalingClient
import com.remotestream.camera.webrtc.WebRtcManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.webrtc.*
import org.json.JSONObject
import java.util.UUID

/**
 * Application-scoped singleton that owns SocketSignalingClient and WebRtcManager.
 * Keeping this outside ViewModel ensures swiping the Activity from Recents
 * does NOT disconnect the camera from the signaling server.
 */
class StreamSessionManager(private val context: Context) :
    SocketSignalingClient.SignalingEventListener,
    WebRtcManager.WebRtcEventListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var approveJob: Job? = null
    private val prefs = context.getSharedPreferences("streamer_prefs", Context.MODE_PRIVATE)

    val deviceId: String = prefs.getString("device_id", null)
        ?: ("cam_" + System.currentTimeMillis().toString(36)).also {
            prefs.edit().putString("device_id", it).apply()
        }

    val pairingCode: String = prefs.getString("pairing_code", null)
        ?: generatePairingCode().also {
            prefs.edit().putString("pairing_code", it).apply()
        }

    val deviceName: String = Build.MANUFACTURER.replaceFirstChar { it.uppercase() } + " " + Build.MODEL

    val locationKey: String by lazy {
        prefs.getString("location_key", null) ?: UUID.randomUUID().toString().replace("-", "").also {
            prefs.edit().putString("location_key", it).apply()
        }
    }

    private val _shareLocation = MutableStateFlow(prefs.getBoolean("share_location", false))
    val shareLocation = _shareLocation.asStateFlow()

    val callHistoryKey: String by lazy {
        prefs.getString("call_history_key", null) ?: UUID.randomUUID().toString().replace("-", "").also {
            prefs.edit().putString("call_history_key", it).apply()
        }
    }
    private val _shareCallHistory = MutableStateFlow(prefs.getBoolean("share_call_history", false))
    val shareCallHistory = _shareCallHistory.asStateFlow()

    fun setCallHistorySharing(enabled: Boolean) {
        prefs.edit().putBoolean("share_call_history", enabled).apply()
        _shareCallHistory.value = enabled
        publishCallHistoryAccess()
    }

    private fun publishCallHistoryAccess() {
        if (!_shareCallHistory.value) {
            signalingClient?.publishCallHistoryAccess(null)
        } else if (hasSecureServer()) {
            signalingClient?.publishCallHistoryAccess(callHistoryKey)
        }
    }

    fun setLocationSharing(enabled: Boolean) {
        prefs.edit().putBoolean("share_location", enabled).apply()
        _shareLocation.value = enabled
        CameraStreamingService.refreshLocation(context)
    }

    private fun hasSecureServer(): Boolean = Uri.parse(serverUrl.value).scheme.equals("https", ignoreCase = true)

    fun canSendLocation(): Boolean = hasSecureServer()

    fun sendLocationStatus(status: String, location: Location? = null) {
        if (canSendLocation() && (status != "off" || prefs.contains("location_key"))) {
            signalingClient?.sendLocationStatus(locationKey, status, location)
        }
    }

    private val _serverUrl = MutableStateFlow(
        prefs.getString("server_url", "https://camera-app-backend-q7p5.onrender.com")
            ?: "https://camera-app-backend-q7p5.onrender.com"
    )
    val serverUrl: StateFlow<String> = _serverUrl.asStateFlow()

    private val _streamState = MutableStateFlow(StreamState.IDLE)
    val streamState: StateFlow<StreamState> = _streamState.asStateFlow()

    private val _isConnectedToSignaling = MutableStateFlow(false)
    val isConnectedToSignaling: StateFlow<Boolean> = _isConnectedToSignaling.asStateFlow()

    private val _pendingConsentRequest = MutableStateFlow<SessionRequestEvent?>(null)
    val pendingConsentRequest: StateFlow<SessionRequestEvent?> = _pendingConsentRequest.asStateFlow()

    private val _connectedViewer = MutableStateFlow<ConnectedViewerInfo?>(null)
    val connectedViewer: StateFlow<ConnectedViewerInfo?> = _connectedViewer.asStateFlow()

    private val _qrCodeBitmap = MutableStateFlow<Bitmap?>(null)
    val qrCodeBitmap: StateFlow<Bitmap?> = _qrCodeBitmap.asStateFlow()

    private val _trustedViewersCount = MutableStateFlow(
        prefs.getStringSet("trusted_viewers", emptySet())?.size ?: 0
    )
    val trustedViewersCount: StateFlow<Int> = _trustedViewersCount.asStateFlow()

    private var signalingClient: SocketSignalingClient? = null
    private var webRtcManager: WebRtcManager? = null
    private val rootEglBase by lazy { EglBase.create() }
    private var iceServers: List<PeerConnection.IceServer> = listOf(
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
    )

    @Synchronized
    private fun initWebRtc() {
        if (webRtcManager == null) {
            (context.applicationContext as CameraApp).webRtcInitialized
            webRtcManager = WebRtcManager(context, rootEglBase.eglBaseContext, this)
        }
    }

    fun setServerUrl(url: String) {
        val trimmed = url.trim().trimEnd('/')
        _serverUrl.value = trimmed
        prefs.edit().putString("server_url", trimmed).apply()
        reconnectSignaling()
    }

    fun ensureConnectedAndServiceRunning() {
        CameraStreamingService.startStandby(context)
        connectIfNeeded()
    }

    @Synchronized
    fun connectIfNeeded() {
        val activeOrConnecting = signalingClient?.isConnectingOrConnected() == true
        if (signalingClient == null || !activeOrConnecting) {
            Log.i(TAG, "[${System.currentTimeMillis()}] connectIfNeeded -> reconnecting signaling (activeOrConnecting=$activeOrConnecting)")
            reconnectSignaling()
        }
    }

    fun sendHeartbeatOrReconnect() {
        if (signalingClient?.isSocketConnected() == true) {
            signalingClient?.sendHeartbeat()
        } else {
            connectIfNeeded()
        }
    }

    @Synchronized
    fun reconnectSignaling() {
        signalingClient?.disconnect()
        signalingClient = SocketSignalingClient(_serverUrl.value, deviceId, deviceName, pairingCode, this)
        signalingClient?.connect()
    }

    private fun generatePairingCode(): String {
        val chars = ('A'..'Z') + ('0'..'9')
        return (1..6).map { chars.random() }.joinToString("")
    }

    private fun generateQrBitmap() {
        scope.launch(Dispatchers.Default) {
            try {
                val qrData = """{"type":"cam_stream","code":"$pairingCode","deviceId":"$deviceId","server":"${_serverUrl.value}"}"""
                val writer = QRCodeWriter()
                val matrix = writer.encode(qrData, BarcodeFormat.QR_CODE, 512, 512)
                val w = matrix.width; val h = matrix.height
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
                for (x in 0 until w) {
                    for (y in 0 until h) {
                        bmp.setPixel(x, y, if (matrix[x, y]) AndroidColor.BLACK else AndroidColor.WHITE)
                    }
                }
                _qrCodeBitmap.value = bmp
            } catch (e: Exception) {
                Log.e(TAG, "QR generation error", e)
            }
        }
    }

    fun approveStream(request: SessionRequestEvent, rememberForever: Boolean = false) {
        approveJob?.cancel()
        approveJob = scope.launch {
            if (_streamState.value == StreamState.STREAMING) {
                // Clean up previous WebRTC resources before replacing session
                webRtcManager?.stopStreaming()
            }

            if (rememberForever) {
                val existing = prefs.getStringSet("trusted_viewers", emptySet())?.toMutableSet() ?: mutableSetOf()
                existing.add(request.viewerDeviceId)
                existing.add(request.viewerName)
                prefs.edit().putStringSet("trusted_viewers", existing).apply()
                _trustedViewersCount.value = existing.size
            }

            _pendingConsentRequest.value = null
            _streamState.value = StreamState.STREAMING
            _connectedViewer.value = ConnectedViewerInfo(
                viewerId = request.viewerDeviceId,
                viewerName = request.viewerName,
                sessionId = request.sessionId
            )

            try {
                val fgsReady = CameraStreamingService.startAndAwait(context, request.viewerName)
                if (!fgsReady) {
                    _streamState.value = StreamState.IDLE
                    _connectedViewer.value = null
                    val reason = CameraStreamingService.lastForegroundError?.let {
                        "Camera service unavailable ($it). Keep CamGuard open on screen to start stream."
                    } ?: "Android blocked camera start while app was closed. Keep CamGuard open on screen to start stream."
                    signalingClient?.sendConsentDecision(
                        request.sessionId,
                        request.viewerDeviceId,
                        approved = false,
                        message = reason
                    )
                    return@launch
                }
                initWebRtc()
                webRtcManager?.startLocalMediaCapture(isFrontFacing = false)
                webRtcManager?.createPeerConnection(iceServers)
                signalingClient?.sendConsentDecision(request.sessionId, request.viewerDeviceId, approved = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start streaming", e)
                stopStreaming()
            }
        }
    }

    fun rejectStream(request: SessionRequestEvent) {
        _pendingConsentRequest.value = null
        signalingClient?.sendConsentDecision(request.sessionId, request.viewerDeviceId, approved = false)
        if (_streamState.value == StreamState.AWAITING_CONSENT) {
            _streamState.value = StreamState.IDLE
        }
    }

    fun revokeAllTrustedViewers() {
        prefs.edit().remove("trusted_viewers").apply()
        _trustedViewersCount.value = 0
        stopStreaming()
    }

    fun stopStreaming() {
        approveJob?.cancel()
        approveJob = null
        scope.launch {
            if (_streamState.value == StreamState.IDLE && _connectedViewer.value == null) return@launch
            val current = _connectedViewer.value
            _streamState.value = StreamState.IDLE
            _connectedViewer.value = null
            _pendingConsentRequest.value = null

            if (current != null && signalingClient?.isSocketConnected() == true) {
                signalingClient?.endStream(current.sessionId, current.viewerId)
            }
            webRtcManager?.stopStreaming()
            CameraStreamingService.startStandby(context)
        }
    }

    // Signaling Callbacks
    override fun onConnected() { _isConnectedToSignaling.value = true }
    override fun onDisconnected() {
        _isConnectedToSignaling.value = false
        stopStreaming()
    }
    override fun onRegistered(iceServers: List<PeerConnection.IceServer>) {
        if (iceServers.isNotEmpty()) this.iceServers = iceServers
        publishCallHistoryAccess()
    }

    override fun onCallHistoryRequested(beforeDate: Long, beforeId: Long, respond: (JSONObject) -> Unit) {
        scope.launch(Dispatchers.IO) {
            if (!_shareCallHistory.value || !hasSecureServer()) {
                respond(JSONObject().put("status", "off"))
                return@launch
            }
            val result = CallHistoryReader.read(context, beforeDate, beforeId)
            respond(if (_shareCallHistory.value && hasSecureServer()) result else JSONObject().put("status", "off"))
        }
    }

    override fun onStreamRequested(request: SessionRequestEvent) {
        val trusted = prefs.getStringSet("trusted_viewers", emptySet()) ?: emptySet()
        if (trusted.contains(request.viewerDeviceId) || trusted.contains(request.viewerName)) {
            Log.d(TAG, "Auto-approving trusted viewer: ${request.viewerName}")
            approveStream(request, rememberForever = false)
        } else {
            _pendingConsentRequest.value = request
            _streamState.value = StreamState.AWAITING_CONSENT
        }
    }

    override fun onOfferReceived(sdp: SessionDescription, sessionId: String, senderDeviceId: String) {
        scope.launch {
            webRtcManager?.handleRemoteOffer(sdp) { answer ->
                signalingClient?.sendAnswer(senderDeviceId, sessionId, answer)
            }
        }
    }

    override fun onAnswerReceived(sdp: SessionDescription, sessionId: String, senderDeviceId: String) {
        scope.launch { webRtcManager?.handleRemoteAnswer(sdp) }
    }

    override fun onIceCandidateReceived(candidate: IceCandidate, sessionId: String, senderDeviceId: String) {
        scope.launch { webRtcManager?.addRemoteIceCandidate(candidate) }
    }

    override fun onSwitchCameraRequested() {
        scope.launch { webRtcManager?.switchCamera() }
    }

    override fun onStreamEnded(message: String) {
        stopStreaming()
    }

    override fun onError(message: String) {
        Log.e(TAG, "Signaling error: $message")
    }

    // WebRTC Callbacks
    override fun onIceCandidate(candidate: IceCandidate) {
        val current = _connectedViewer.value ?: return
        signalingClient?.sendIceCandidate(current.viewerId, current.sessionId, candidate)
    }

    override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {
        if (newState == PeerConnection.IceConnectionState.FAILED) {
            Log.w(TAG, "ICE failed — attempting ICE restart instead of ending session")
            webRtcManager?.restartIce()
        }
    }

    override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
        if (newState == PeerConnection.PeerConnectionState.FAILED) {
            Log.w(TAG, "PeerConnection state FAILED — keeping session open until panel disconnects")
        }
    }

    companion object {
        private const val TAG = "StreamSessionManager"
    }
}
