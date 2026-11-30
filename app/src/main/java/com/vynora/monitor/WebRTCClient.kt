package com.vynora.monitor

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.webrtc.*
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

enum class ShareMode(val wireName: String) {
    SCREEN("screen"),
    CAMERA_FRONT("camera_front"),
    CAMERA_BACK("camera_back");

    companion object {
        fun fromWire(s: String): ShareMode? = values().firstOrNull { it.wireName == s }
    }
}

class WebRTCClient(private val context: Context, private val deviceId: String) {
    private val TAG = "VYNORA_WEBRTC"
    private val API_BASE = "https://vynora-shadow.vercel.app"
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val executor = Executors.newSingleThreadScheduledExecutor()
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var videoCapturer: VideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var eglBase: EglBase? = null
    private var peerConnection: PeerConnection? = null
    private var videoSender: RtpSender? = null
    private var answerExecutor: java.util.concurrent.ScheduledExecutorService? = null
    private var iceExecutor: java.util.concurrent.ScheduledExecutorService? = null

    private var currentMode: ShareMode = ShareMode.SCREEN
    private var screenCaptureIntent: Intent? = null
    private var isSwitching: Boolean = false

    // Target resolusi — bisa di-override untuk low-end device
    private val screenShortSide = 1080  // 1080p (HD ready+, portrait)
    private val cameraWidth = 1280
    private val cameraHeight = 720
    private val targetFps = 30

    private fun showToast(msg: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    // ============================================================
    // START
    // ============================================================
    fun startStreaming(intent: Intent) {
        this.screenCaptureIntent = intent
        Handler(Looper.getMainLooper()).post {
            try {
                Log.d(TAG, "Memulai inisialisasi WebRTC...")
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context)
                        .createInitializationOptions()
                )
                eglBase = EglBase.create()
                val encoderFactory = DefaultVideoEncoderFactory(eglBase!!.eglBaseContext, true, true)
                val decoderFactory = DefaultVideoDecoderFactory(eglBase!!.eglBaseContext)

                peerConnectionFactory = PeerConnectionFactory.builder()
                    .setVideoEncoderFactory(encoderFactory)
                    .setVideoDecoderFactory(decoderFactory)
                    .createPeerConnectionFactory()

                startCapturerForMode(ShareMode.SCREEN)
                createNewConnection()
                startResetPolling()
                startCommandPolling()
                updateDeviceSource(ShareMode.SCREEN)

                showToast("WebRTC Siap. Menunggu Orang Tua...")
                Log.d(TAG, "WebRTC Siap (mode=${currentMode.wireName})")
            } catch (e: Exception) {
                Log.e(TAG, "FATAL ERROR Gagal memulai WebRTC", e)
                showToast("Gagal memulai layar: ${e.message}")
            }
        }
    }

    // ============================================================
    // CAPTURER FACTORY
    // ============================================================
    private fun startCapturerForMode(mode: ShareMode) {
        if (mode != ShareMode.SCREEN) {
            val granted = ContextCompat.checkSelfPermission(
                context, Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                throw IllegalStateException("Izin kamera belum diberikan. Buka app & izinkan.")
            }
        }

        videoSource = peerConnectionFactory?.createVideoSource(false)

        // Reuse surfaceTextureHelper yang sudah ada, atau buat baru
        if (surfaceTextureHelper == null) {
            surfaceTextureHelper = SurfaceTextureHelper.create("CaptureThread", eglBase!!.eglBaseContext)
        }

        videoCapturer = when (mode) {
            ShareMode.SCREEN -> {
                val intent = screenCaptureIntent
                    ?: throw IllegalStateException("Screen capture intent null")
                ScreenCapturerAndroid(intent, object : MediaProjection.Callback() {
                    override fun onStop() {
                        Log.d(TAG, "MediaProjection stopped")
                    }
                })
            }
            ShareMode.CAMERA_FRONT -> {
                val enumerator = Camera2Enumerator(context)
                val name = enumerator.deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
                    ?: throw IllegalStateException("Tidak ada kamera depan")
                createCameraCapturer(name)
            }
            ShareMode.CAMERA_BACK -> {
                val enumerator = Camera2Enumerator(context)
                val name = enumerator.deviceNames.firstOrNull { enumerator.isBackFacing(it) }
                    ?: throw IllegalStateException("Tidak ada kamera belakang")
                createCameraCapturer(name)
            }
        }

        videoCapturer?.initialize(surfaceTextureHelper, context, videoSource?.capturerObserver)

        // Mulai capture dengan resolusi TINGGI
        try {
            when (mode) {
                ShareMode.SCREEN -> {
                    val (w, h) = calculateScreenResolution()
                    Log.d(TAG, "Screen capture resolusi: ${w}x${h} @ ${targetFps}fps")
                    videoCapturer?.startCapture(w, h, targetFps)
                }
                else -> {
                    Log.d(TAG, "Camera capture resolusi: ${cameraWidth}x${cameraHeight} @ ${targetFps}fps")
                    videoCapturer?.startCapture(cameraWidth, cameraHeight, targetFps)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "startCapture gagal: ${e.message}", e)
            // Fallback ke 720p kalau resolusi tinggi tidak didukung
            try {
                videoCapturer?.startCapture(720, 1280, 24)
                Log.w(TAG, "Fallback ke 720p")
            } catch (e2: Exception) {
                Log.e(TAG, "Fallback juga gagal", e2)
                throw e2
            }
        }

        currentMode = mode
        Log.d(TAG, "Capturer aktif: ${mode.wireName}")
    }

    private fun createCameraCapturer(name: String): CameraVideoCapturer {
        return Camera2Capturer(context, name, object : CameraVideoCapturer.CameraEventsHandler {
            override fun onCameraError(s: String?) {
                Log.e(TAG, "Camera error: $s")
            }
            override fun onCameraDisconnected() {
                Log.e(TAG, "Camera disconnected")
            }
            override fun onCameraFreezed(s: String?) {
                Log.w(TAG, "Camera frozen: $s")
            }
            override fun onCameraOpening(s: String?) {
                Log.d(TAG, "Camera opening: $s")
            }
            override fun onFirstFrameAvailable() {
                Log.d(TAG, "First camera frame available")
            }
            override fun onCameraClosed() {
                Log.d(TAG, "Camera closed")
            }
        })
    }

    private fun calculateScreenResolution(): Pair<Int, Int> {
        val dm = context.resources.displayMetrics
        val nativeW = dm.widthPixels
        val nativeH = dm.heightPixels
        val shortSide = minOf(nativeW, nativeH)

        // Downscale kalau terlalu besar, atau upscale kalau native < 1080
        val scale = screenShortSide.toFloat() / shortSide
        val rawW = (nativeW * scale).toInt()
        val rawH = (nativeH * scale).toInt()

        // Pastikan even number (WebRTC kadang crash dengan odd size)
        val w = (rawW / 2) * 2
        val h = (rawH / 2) * 2
        return Pair(w, h)
    }

    // ============================================================
    // SWITCH SOURCE (dipanggil dari command polling)
    // ============================================================
    private fun switchSource(mode: ShareMode) {
        if (mode == currentMode || isSwitching) return
        isSwitching = true

        Handler(Looper.getMainLooper()).post {
            try {
                Log.d(TAG, "Switching: ${currentMode.wireName} -> ${mode.wireName}")

                // Stop & dispose capturer lama
                try {
                    videoCapturer?.stopCapture()
                    videoCapturer?.dispose()
                } catch (e: Exception) {
                    Log.w(TAG, "Error stop old capturer: ${e.message}")
                }
                videoCapturer = null
                videoSource?.dispose()
                videoSource = null

                // Buat capturer baru
                startCapturerForMode(mode)

                // Recreate peer connection dengan source baru
                createNewConnection()
                updateDeviceSource(mode)

                showToast("Beralih ke ${labelFor(mode)}")
            } catch (e: Exception) {
                Log.e(TAG, "Switch source gagal", e)
                showToast("Gagal switch: ${e.message}")
                // Coba balik ke mode lama
                try {
                    startCapturerForMode(currentMode)
                    createNewConnection()
                } catch (e2: Exception) {
                    Log.e(TAG, "Recovery juga gagal", e2)
                }
            } finally {
                isSwitching = false
            }
        }
    }

    private fun labelFor(mode: ShareMode) = when (mode) {
        ShareMode.SCREEN -> "Layar"
        ShareMode.CAMERA_FRONT -> "Kamera Depan"
        ShareMode.CAMERA_BACK -> "Kamera Belakang"
    }

    // ============================================================
    // COMMAND POLLING
    // ============================================================
    private fun startCommandPolling() {
        executor.scheduleWithFixedDelay({
            val request = Request.Builder()
                .url("$API_BASE/api/signaling/command/$deviceId")
                .build()
            client.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    if (!response.isSuccessful) return
                    val body = response.body?.string() ?: return
                    try {
                        val cmdStr = JSONObject(body).optString("command", "")
                        if (cmdStr.isEmpty() || cmdStr == "null") return
                        Log.d(TAG, "Command diterima: $cmdStr")
                        val mode = ShareMode.fromWire(cmdStr)
                        if (mode != null && mode != currentMode) switchSource(mode)
                    } catch (e: Exception) {
                        Log.e(TAG, "Parse command error", e)
                    }
                }
            })
        }, 0, 2, TimeUnit.SECONDS)
    }

    // ============================================================
    // DEVICE SOURCE UPDATE
    // ============================================================
    private fun updateDeviceSource(mode: ShareMode) {
        val json = JSONObject().apply {
            put("device_id", deviceId)
            put("source", mode.wireName)
        }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url("$API_BASE/api/devices/source")
            .post(body).build()
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) { response.close() }
        })
    }

    // ============================================================
    // PEER CONNECTION
    // ============================================================
    private fun createNewConnection() {
        // Cleanup koneksi lama
        videoSender = null
        peerConnection?.close()
        peerConnection = null

        val iceServers = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("turn:global.relay.metered.ca:80")
                .setUsername("49e044d156579e73db8bc010")
                .setPassword("n6/eFZoSEq6DWzEV")
                .createIceServer(),
            PeerConnection.IceServer.builder("turn:global.relay.metered.ca:443")
                .setUsername("49e044d156579e73db8bc010")
                .setPassword("n6/eFZoSEq6DWzEV")
                .createIceServer()
        )

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            // Kunci untuk konten detail (screen)
            enableCpuOveruseDetection = true
        }

        peerConnection = peerConnectionFactory?.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate?) {
                candidate?.let { sendIceCandidate(it) }
            }
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {
                Log.d(TAG, "Signaling State: $state")
            }
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                Log.d(TAG, "ICE Connection State: $state")
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED -> showToast("✅ Terhubung")
                    PeerConnection.IceConnectionState.FAILED -> showToast("❌ Koneksi gagal")
                    else -> {}
                }
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                Log.d(TAG, "ICE Gathering: $state")
            }
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
        })

        // Tambah video track
        val newVideoTrack = peerConnectionFactory?.createVideoTrack("video0", videoSource)
        if (newVideoTrack != null) {
            videoSender = peerConnection?.addTrack(newVideoTrack, listOf("stream0"))
            Log.d(TAG, "Video track ditambahkan (source=${currentMode.wireName})")
        }

        createOffer()
    }

    // ============================================================
    // SDP OFFER + BITRATE
    // ============================================================
    private fun createOffer() {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
        }

        peerConnection?.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                sdp?.let {
                    Log.d(TAG, "SDP Offer dibuat, mengirim...")

                    // ✅ Set bitrate SETELAH setLocalDescription (paling reliable)
                    peerConnection?.setLocalDescription(object : SdpObserver {
                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onSetSuccess() {
                            applyBitrate()
                            sendSdpOffer(it.description)
                        }
                        override fun onCreateFailure(p0: String?) {}
                        override fun onSetFailure(error: String?) {
                            Log.e(TAG, "setLocalDescription gagal: $error")
                        }
                    }, it)
                }
            }
            override fun onCreateFailure(error: String?) {
                Log.e(TAG, "GAGAL BUAT OFFER: $error")
            }
            override fun onSetSuccess() {}
            override fun onSetFailure(error: String?) {
                Log.e(TAG, "setLocalDescription gagal: $error")
            }
        }, constraints)
    }

    /**
     * ✅ KUNCI UTAMA agar layar JERNIH:
     * - Screen: 4 Mbps, maintain-resolution
     * - Camera: 2.5 Mbps, balanced
     */
    private fun applyBitrate() {
        try {
            val sender = videoSender ?: return
            val params = sender.parameters
            val isScreen = currentMode == ShareMode.SCREEN

            val targetBitrate = if (isScreen) 4_000_000 else 2_500_000
            val targetFps = if (isScreen) 30 else 24

            if (params.encodings.isNullOrEmpty()) {
                params.encodings = listOf(RtpParameters.Encoding("enc0", true, 1.0))
            }

            params.encodings.forEach { enc ->
                enc.maxBitrateBps = targetBitrate
                enc.maxFramerate = targetFps
                enc.networkPriority = RtpParameters.NetworkPriority.HIGH
            }

            params.degradationPreference = if (isScreen)
                RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            else
                RtpParameters.DegradationPreference.BALANCED

            val success = sender.setParameters(params)
            Log.d(TAG, "applyBitrate: source=${currentMode.wireName}, " +
                    "bitrate=${targetBitrate / 1000}kbps, success=$success")
        } catch (e: Exception) {
            Log.e(TAG, "applyBitrate gagal: ${e.message}", e)
        }
    }

    private fun sendSdpOffer(sdp: String) {
        val json = JSONObject().apply {
            put("device_id", deviceId)
            put("sdp", sdp)
        }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url("$API_BASE/api/signaling/offer")
            .post(body).build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.e(TAG, "Kirim offer gagal: ${e.message}")
            }
            override fun onResponse(call: Call, response: Response) {
                if (response.isSuccessful) {
                    Log.d(TAG, "Offer terkirim. Source=${currentMode.wireName}")
                    startPollingAnswer()
                    startPollingIce()
                } else {
                    Log.e(TAG, "Server tolak offer: ${response.code}")
                }
            }
        })
    }

    // ============================================================
    // RESET POLLING
    // ============================================================
    private fun startResetPolling() {
        executor.scheduleWithFixedDelay({
            val request = Request.Builder()
                .url("$API_BASE/api/signaling/reset/$deviceId")
                .build()
            client.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    if (!response.isSuccessful) return
                    val body = response.body?.string() ?: return
                    try {
                        if (JSONObject(body).getBoolean("reset")) {
                            Log.d(TAG, "Reset diterima dari Parent")
                            Handler(Looper.getMainLooper()).post {
                                answerExecutor?.shutdown()
                                iceExecutor?.shutdown()
                                createNewConnection()
                            }
                        }
                    } catch (e: Exception) {}
                }
            })
        }, 0, 3, TimeUnit.SECONDS)
    }

    // ============================================================
    // ICE
    // ============================================================
    private fun sendIceCandidate(candidate: IceCandidate) {
        val json = JSONObject().apply {
            put("device_id", deviceId)
            put("role", "child")
            put("candidate", JSONObject().apply {
                put("candidate", candidate.sdp)
                put("sdpMid", candidate.sdpMid)
                put("sdpMLineIndex", candidate.sdpMLineIndex)
            })
        }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url("$API_BASE/api/signaling/ice")
            .post(body).build()
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) { response.close() }
        })
    }

    private fun startPollingAnswer() {
        if (answerExecutor != null && !answerExecutor!!.isShutdown) return
        answerExecutor = Executors.newSingleThreadScheduledExecutor()
        answerExecutor!!.scheduleWithFixedDelay({
            if (peerConnection?.remoteDescription != null) {
                answerExecutor?.shutdown()
                return@scheduleWithFixedDelay
            }
            val request = Request.Builder()
                .url("$API_BASE/api/signaling/answer?device_id=$deviceId")
                .build()
            client.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    if (!response.isSuccessful) return
                    val bodyStr = response.body?.string() ?: return
                    try {
                        val answerSdp = JSONObject(bodyStr).getString("sdp")
                        val answer = SessionDescription(SessionDescription.Type.ANSWER, answerSdp)
                        Handler(Looper.getMainLooper()).post {
                            peerConnection?.setRemoteDescription(object : SdpObserver {
                                override fun onCreateSuccess(p0: SessionDescription?) {}
                                override fun onCreateFailure(p0: String?) {}
                                override fun onSetSuccess() {
                                    Log.d(TAG, "Remote answer set OK")
                                }
                                override fun onSetFailure(error: String?) {
                                    Log.e(TAG, "setRemoteDescription gagal: $error")
                                }
                            }, answer)
                        }
                        answerExecutor?.shutdown()
                    } catch (e: Exception) {
                        Log.e(TAG, "Parse answer error: ${e.message}")
                    }
                }
            })
        }, 0, 2, TimeUnit.SECONDS)
    }

    private fun startPollingIce() {
        if (iceExecutor != null && !iceExecutor!!.isShutdown) return
        iceExecutor = Executors.newSingleThreadScheduledExecutor()
        iceExecutor!!.scheduleWithFixedDelay({
            val request = Request.Builder()
                .url("$API_BASE/api/signaling/ice/$deviceId?role=child")
                .build()
            client.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    if (!response.isSuccessful) return
                    val bodyStr = response.body?.string() ?: return
                    try {
                        val candidates = JSONObject(bodyStr).getJSONArray("candidates")
                        for (i in 0 until candidates.length()) {
                            val c = candidates.getJSONObject(i)
                            val ice = IceCandidate(
                                c.getString("sdpMid"),
                                c.getInt("sdpMLineIndex"),
                                c.getString("candidate")
                            )
                            Handler(Looper.getMainLooper()).post {
                                peerConnection?.addIceCandidate(ice)
                            }
                        }
                    } catch (e: Exception) {}
                }
            })
        }, 0, 2, TimeUnit.SECONDS)
    }

    // ============================================================
    // CLEANUP
    // ============================================================
    fun close() {
        Handler(Looper.getMainLooper()).post {
            try {
                videoCapturer?.stopCapture()
                videoCapturer?.dispose()
                videoCapturer = null
                videoSource?.dispose()
                videoSource = null
                surfaceTextureHelper?.dispose()
                surfaceTextureHelper = null
                peerConnection?.close()
                peerConnection = null
                peerConnectionFactory?.dispose()
                eglBase?.release()
            } catch (e: Exception) {
                Log.e(TAG, "Error close", e)
            }
        }
        executor.shutdown()
        answerExecutor?.shutdown()
        iceExecutor?.shutdown()
    }
}
