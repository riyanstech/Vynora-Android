package com.vynora.monitor

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjection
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

class WebRTCClient(
    private val context: Context,
    private val deviceId: String,
    private var screenCaptureIntent: Intent? = null
) {
    private val TAG = "VYNORA_WEBRTC"
    private val API_BASE = "https://vynora-shadow.vercel.app"
    private val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()

    private val executor = Executors.newSingleThreadScheduledExecutor()
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var videoCapturer: VideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var eglBase: EglBase? = null
    private var peerConnection: PeerConnection? = null
    private var videoSender: RtpSender? = null
    
    private var currentMode: ShareMode = ShareMode.SCREEN
    private var answerExecutor: java.util.concurrent.ScheduledExecutorService? = null
    private var iceExecutor: java.util.concurrent.ScheduledExecutorService? = null

    private fun showToast(msg: String) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
    }

    fun startStreaming(intent: Intent) {
        this.screenCaptureIntent = intent
        Handler(Looper.getMainLooper()).post {
            try {
                PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
                eglBase = EglBase.create()
                peerConnectionFactory = PeerConnectionFactory.builder()
                    .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase!!.eglBaseContext, true, true))
                    .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase!!.eglBaseContext))
                    .createPeerConnectionFactory()

                startCapturerForMode(ShareMode.SCREEN)
                createNewConnection()
                startResetPolling()
                startCommandPolling()
                updateDeviceSource(ShareMode.SCREEN)
            } catch (e: Exception) {
                Log.e(TAG, "FATAL ERROR", e)
            }
        }
    }

    fun updateScreenIntent(newIntent: Intent) {
        this.screenCaptureIntent = newIntent
        Handler(Looper.getMainLooper()).post {
            try {
                videoCapturer?.stopCapture()
                videoCapturer?.dispose()
                videoCapturer = null
                videoSource?.dispose()
                videoSource = null

                currentMode = ShareMode.SCREEN
                startCapturerForMode(ShareMode.SCREEN)
                createNewConnection()
                updateDeviceSource(ShareMode.SCREEN)
                showToast("Beralih ke Layar")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to switch to screen", e)
            }
        }
    }

    private fun startCapturerForMode(mode: ShareMode) {
        if (mode != ShareMode.SCREEN && ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            throw IllegalStateException("Izin kamera belum diberikan")
        }

        videoSource = peerConnectionFactory?.createVideoSource(false)
        if (surfaceTextureHelper == null) surfaceTextureHelper = SurfaceTextureHelper.create("CaptureThread", eglBase!!.eglBaseContext)

        videoCapturer = when (mode) {
            ShareMode.SCREEN -> {
                val intent = screenCaptureIntent ?: throw IllegalStateException("Intent screen null")
                ScreenCapturerAndroid(intent, object : MediaProjection.Callback() {})
            }
            ShareMode.CAMERA_FRONT -> {
                val enum = Camera2Enumerator(context)
                val name = enum.deviceNames.firstOrNull { enum.isFrontFacing(it) } ?: throw IllegalStateException("No front cam")
                Camera2Capturer(context, name, null)
            }
            ShareMode.CAMERA_BACK -> {
                val enum = Camera2Enumerator(context)
                val name = enum.deviceNames.firstOrNull { enum.isBackFacing(it) } ?: throw IllegalStateException("No back cam")
                Camera2Capturer(context, name, null)
            }
        }

        videoCapturer?.initialize(surfaceTextureHelper, context, videoSource?.capturerObserver)
        
        // ✅ PERBAIKAN: Kembalikan ke resolusi tinggi (maksimal 1080p)
        when (mode) {
            ShareMode.SCREEN -> {
                val (w, h) = calculateHighResolution()
                Log.d(TAG, "Screen resolusi: ${w}x${h}")
                videoCapturer?.startCapture(w, h, 30)
            }
            else -> videoCapturer?.startCapture(1280, 720, 30)
        }
        currentMode = mode
    }

    private fun calculateHighResolution(): Pair<Int, Int> {
        val dm = context.resources.displayMetrics
        var w = dm.widthPixels
        var h = dm.heightPixels
        val maxDim = 1080 // Batas 1080p (Full HD) agar encoder tidak lag di awal
        if (w > maxDim || h > maxDim) {
            val scale = maxDim.toFloat() / maxOf(w, h)
            w = (w * scale).toInt()
            h = (h * scale).toInt()
        }
        return Pair(w / 2 * 2, h / 2 * 2) // Pastikan genap
    }

    private fun switchSource(mode: ShareMode) {
        if (mode == currentMode) return
        Handler(Looper.getMainLooper()).post {
            try {
                try {
                    videoCapturer?.stopCapture()
                    videoCapturer?.dispose()
                } catch (e: Exception) {}
                videoCapturer = null
                videoSource?.dispose()
                videoSource = null

                startCapturerForMode(mode)
                createNewConnection()
                updateDeviceSource(mode)
                showToast("Beralih ke ${labelFor(mode)}")
            } catch (e: Exception) {
                showToast("Gagal switch: ${e.message}")
            }
        }
    }

    private fun labelFor(mode: ShareMode) = when (mode) {
        ShareMode.SCREEN -> "Layar"
        ShareMode.CAMERA_FRONT -> "Kamera Depan"
        ShareMode.CAMERA_BACK -> "Kamera Belakang"
    }

    private fun startCommandPolling() {
        // ✅ OPTIMASI: Cek command setiap 1 detik (sebelumnya 2 detik)
        executor.scheduleWithFixedDelay({
            val req = Request.Builder().url("$API_BASE/api/signaling/command/$deviceId").build()
            client.newCall(req).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    if (!response.isSuccessful) return
                    val body = response.body?.string() ?: return
                    try {
                        val cmdStr = JSONObject(body).optString("command", "")
                        if (cmdStr.isEmpty() || cmdStr == "null") return
                        
                        if (cmdStr == "screen") {
                            val intent = Intent(context, ScreenPermissionActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(intent)
                        } else {
                            val mode = ShareMode.fromWire(cmdStr)
                            if (mode != null) switchSource(mode)
                        }
                    } catch (e: Exception) {}
                }
            })
        }, 0, 1, TimeUnit.SECONDS)
    }

    private fun updateDeviceSource(mode: ShareMode) {
        val json = JSONObject().apply { put("device_id", deviceId); put("source", mode.wireName) }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url("$API_BASE/api/devices/source").post(body).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) { response.close() }
        })
    }

    private fun createNewConnection() {
        answerExecutor?.shutdownNow(); answerExecutor = null
        iceExecutor?.shutdownNow(); iceExecutor = null
        videoSender = null
        peerConnection?.close()
        peerConnection = null

        val iceServers = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("turn:global.relay.metered.ca:80").setUsername("49e044d156579e73db8bc010").setPassword("n6/eFZoSEq6DWzEV").createIceServer()
        )
        
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply { 
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            // ✅ OPTIMASI: Kumpulkan ICE Candidate lebih awal (pre-gathering)
            iceCandidatePoolSize = 5 
        }

        peerConnection = peerConnectionFactory?.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate?) { c?.let { sendIceCandidate(it) } }
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(r: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
            override fun onAddStream(s: MediaStream?) {}
            override fun onRemoveStream(s: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {}
        })

        peerConnectionFactory?.createVideoTrack("video0", videoSource)?.let {
            videoSender = peerConnection?.addTrack(it, listOf("stream0"))
        }
        createOffer()
    }

    private fun createOffer() {
        val constraints = MediaConstraints().apply { mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false")) }
        peerConnection?.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                sdp?.let {
                    peerConnection?.setLocalDescription(object : SdpObserver {
                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onSetSuccess() {
                            applyBitrate()
                            sendSdpOffer(it.description)
                        }
                        override fun onCreateFailure(p0: String?) {}
                        override fun onSetFailure(e: String?) {}
                    }, it)
                }
            }
            override fun onCreateFailure(e: String?) {}
            override fun onSetSuccess() {}
            override fun onSetFailure(e: String?) {}
        }, constraints)
    }

    private fun applyBitrate() {
        try {
            val params = videoSender?.parameters ?: return
            if (params.encodings.isNullOrEmpty()) return
            params.encodings.forEach { enc ->
                // Bitrate tinggi untuk layar (4Mbps) agar tajam, kamera 2.5Mbps
                enc.maxBitrateBps = if (currentMode == ShareMode.SCREEN) 4_000_000 else 2_500_000
                enc.maxFramerate = 30
            }
            params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            videoSender?.setParameters(params)
        } catch (e: Exception) {
            Log.e(TAG, "applyBitrate error", e)
        }
    }

    private fun startResetPolling() {
        executor.scheduleWithFixedDelay({
            client.newCall(Request.Builder().url("$API_BASE/api/signaling/reset/$deviceId").build()).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    if (response.isSuccessful && (response.body?.string()?.contains("true") == true)) {
                        Handler(Looper.getMainLooper()).post { createNewConnection() }
                    }
                }
            })
        }, 0, 3, TimeUnit.SECONDS)
    }

    private fun sendSdpOffer(sdp: String) {
        val json = JSONObject().apply { put("device_id", deviceId); put("sdp", sdp) }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url("$API_BASE/api/signaling/offer").post(body).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) {
                if (response.isSuccessful) { startPollingAnswer(); startPollingIce() }
            }
        })
    }

    private fun sendIceCandidate(candidate: IceCandidate) {
        val json = JSONObject().apply {
            put("device_id", deviceId); put("role", "child")
            put("candidate", JSONObject().apply { put("candidate", candidate.sdp); put("sdpMid", candidate.sdpMid); put("sdpMLineIndex", candidate.sdpMLineIndex) })
        }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url("$API_BASE/api/signaling/ice").post(body).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) { response.close() }
        })
    }

    private fun startPollingAnswer() {
        if (answerExecutor != null && !answerExecutor!!.isShutdown) return
        answerExecutor = Executors.newSingleThreadScheduledExecutor()
        // ✅ OPTIMASI: Polling setiap 500ms (sebelumnya 2000ms)
        answerExecutor!!.scheduleWithFixedDelay({
            if (peerConnection?.remoteDescription != null) { answerExecutor?.shutdown(); return@scheduleWithFixedDelay }
            client.newCall(Request.Builder().url("$API_BASE/api/signaling/answer?device_id=$deviceId").build()).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    if (!response.isSuccessful) return
                    val bodyStr = response.body?.string() ?: return
                    try {
                        val answer = SessionDescription(SessionDescription.Type.ANSWER, JSONObject(bodyStr).getString("sdp"))
                        Handler(Looper.getMainLooper()).post {
                            peerConnection?.setRemoteDescription(object : SdpObserver {
                                override fun onCreateSuccess(p0: SessionDescription?) {}
                                override fun onCreateFailure(p0: String?) {}
                                override fun onSetSuccess() {}
                                override fun onSetFailure(e: String?) {}
                            }, answer)
                        }
                        answerExecutor?.shutdown()
                    } catch (e: Exception) {}
                }
            })
        }, 0, 500, TimeUnit.MILLISECONDS)
    }

    private fun startPollingIce() {
        if (iceExecutor != null && !iceExecutor!!.isShutdown) return
        iceExecutor = Executors.newSingleThreadScheduledExecutor()
        // ✅ OPTIMASI: Polling setiap 1000ms (sebelumnya 2000ms)
        iceExecutor!!.scheduleWithFixedDelay({
            client.newCall(Request.Builder().url("$API_BASE/api/signaling/ice/$deviceId?role=child").build()).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    if (!response.isSuccessful) return
                    val bodyStr = response.body?.string() ?: return
                    try {
                        val candidates = JSONObject(bodyStr).getJSONArray("candidates")
                        for (i in 0 until candidates.length()) {
                            val c = candidates.getJSONObject(i)
                            val ice = IceCandidate(c.getString("sdpMid"), c.getInt("sdpMLineIndex"), c.getString("candidate"))
                            Handler(Looper.getMainLooper()).post { peerConnection?.addIceCandidate(ice) }
                        }
                    } catch (e: Exception) {}
                }
            })
        }, 0, 1, TimeUnit.SECONDS)
    }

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
            } catch (e: Exception) {}
        }
        executor.shutdown()
        answerExecutor?.shutdown()
        iceExecutor?.shutdown()
    }
}
