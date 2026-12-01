package com.vynora.monitor

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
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
import java.io.ByteArrayOutputStream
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
    private var client = OkHttpClient.Builder()
        .readTimeout(15, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .build()

    private val executor = Executors.newSingleThreadScheduledExecutor()
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var videoCapturer: VideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var eglBase: EglBase? = null
    private var peerConnection: PeerConnection? = null
    private var videoSender: RtpSender? = null

    private var currentMode: ShareMode = ShareMode.SCREEN
    private var isSwitching = false
    private var answerExecutor: java.util.concurrent.ScheduledExecutorService? = null
    private var iceExecutor: java.util.concurrent.ScheduledExecutorService? = null
    private var remoteCmdExecutor: java.util.concurrent.ScheduledExecutorService? = null
    private var commandHandler: CommandHandler? = null

    // ✅ FITUR SCREENSHOT TANPA MENGGANGGU VIDEO
    private var isScreenshotRequested = false
    private var screenshotSink: VideoSink? = null

    private fun showToast(msg: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    fun startStreaming(intent: Intent) {
        this.screenCaptureIntent = intent
        
        // Inisialisasi CommandHandler dengan Callback screenshot
        commandHandler = CommandHandler(context, deviceId) {
            isScreenshotRequested = true // Set flag, nanti VideoSink yang menangkap
        }

        Handler(Looper.getMainLooper()).post {
            try {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context)
                        .createInitializationOptions()
                )
                eglBase = EglBase.create()
                peerConnectionFactory = PeerConnectionFactory.builder()
                    .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase!!.eglBaseContext, true, true))
                    .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase!!.eglBaseContext))
                    .createPeerConnectionFactory()

                startCapturerForMode(ShareMode.SCREEN)
                setupScreenshotSink() // Daftarkan VideoSink
                createNewConnection(withDelay = false)
                
                startResetPolling()
                startCommandPolling()
                startRemoteCommandPolling()
                updateDeviceSource(ShareMode.SCREEN)
            } catch (e: Exception) {
                Log.e(TAG, "FATAL ERROR", e)
            }
        }
    }

    // ✅ SETUP VIDEO SINK UNTUK SCREENSHOT
    private fun setupScreenshotSink() {
        screenshotSink = object : VideoSink {
            override fun onFrame(frame: VideoFrame) {
                if (isScreenshotRequested) {
                    isScreenshotRequested = false // Reset flag
                    Log.d(TAG, "Frame ditangkap untuk Screenshot!")
                    
                    // Konversi Frame YUV ke Bitmap dan kirim ke server di background thread
                    executor.execute {
                        try {
                            val i420Buffer = frame.buffer.toI420()
                            val nv21 = yuvToNv21(i420Buffer)
                            
                            val yuvImage = YuvImage(nv21, ImageFormat.NV21, frame.buffer.width, frame.buffer.height, null)
                            val out = ByteArrayOutputStream()
                            yuvImage.compressToJpeg(Rect(0, 0, frame.buffer.width, frame.buffer.height), 80, out)
                            val imageBytes = out.toByteArray()
                            
                            i420Buffer.release()
                            uploadScreenshot(imageBytes)
                        } catch (e: Exception) {
                            Log.e(TAG, "Gagal memproses frame screenshot", e)
                        }
                    }
                }
                frame.release()
            }
        }
        // Daftarkan sink ke source agar menerima frame
        videoSource?.addSink(screenshotSink)
    }

    // Konversi YUV (I420) ke NV21 (Format standar Android untuk JPEG)
    private fun yuvToNv21(i420: JavaI420Buffer): ByteArray {
        val width = i420.width
        val height = i420.height
        val nv21 = ByteArray(width * height * 3 / 2)
        
        val yBuffer = i420.dataY
        val uBuffer = i420.dataU
        val vBuffer = i420.dataV
        
        // Copy Y
        System.arraycopy(yBuffer, 0, nv21, 0, yBuffer.remaining())
        
        // Interleave V dan U untuk NV21
        val chromaWidth = width / 2
        val chromaHeight = height / 2
        val vOffset = width * height
        val uOffset = vOffset + (width * height) / 4
        
        for (i in 0 until chromaHeight) {
            for (j in 0 until chromaWidth) {
                nv21[vOffset + (i * chromaWidth * 2) + (j * 2)] = vBuffer.get(i * uBuffer.stride() + j)
                nv21[vOffset + (i * chromaWidth * 2) + (j * 2) + 1] = uBuffer.get(i * uBuffer.stride() + j)
            }
        }
        return nv21
    }

    private fun uploadScreenshot(bytes: ByteArray) {
        val requestBody = bytes.toRequestBody("image/jpeg".toMediaType())
        val request = Request.Builder()
            .url("$API_BASE/api/devices/upload_screenshot/$deviceId")
            .post(requestBody).build()
            
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.e(TAG, "Upload screenshot gagal: ${e.message}")
            }
            override fun onResponse(call: Call, response: Response) {
                Log.d(TAG, "Screenshot berhasil diunggah: ${response.isSuccessful}")
            }
        })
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
                setupScreenshotSink() // Re-attach sink karena videoSource baru
                createNewConnection(withDelay = true)
                updateDeviceSource(ShareMode.SCREEN)
                showToast("Beralih ke Layar")
            } catch (e: Exception) {
                Log.e(TAG, "Gagal switch to screen", e)
            }
        }
    }

    private fun startCapturerForMode(mode: ShareMode) {
        if (mode != ShareMode.SCREEN && ContextCompat.checkSelfPermission(
                context, Manifest.permission.CAMERA
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            throw IllegalStateException("Izin kamera belum diberikan")
        }

        videoSource = peerConnectionFactory?.createVideoSource(false)
        if (surfaceTextureHelper == null) {
            surfaceTextureHelper = SurfaceTextureHelper.create("CaptureThread", eglBase!!.eglBaseContext)
        }

        try {
            videoCapturer = when (mode) {
                ShareMode.SCREEN -> {
                    val intent = screenCaptureIntent ?: throw IllegalStateException("Intent screen null")
                    ScreenCapturerAndroid(intent, object : MediaProjection.Callback() {})
                }
                ShareMode.CAMERA_FRONT -> {
                    val enum = Camera2Enumerator(context)
                    val name = enum.deviceNames.firstOrNull { enum.isFrontFacing(it) } ?: throw IllegalStateException("Tidak ada kamera depan")
                    Camera2Capturer(context, name, null)
                }
                ShareMode.CAMERA_BACK -> {
                    val enum = Camera2Enumerator(context)
                    val name = enum.deviceNames.firstOrNull { enum.isBackFacing(it) } ?: throw IllegalStateException("Tidak ada kamera belakang")
                    Camera2Capturer(context, name, null)
                }
            }

            videoCapturer?.initialize(surfaceTextureHelper, context, videoSource?.capturerObserver)

            when (mode) {
                ShareMode.SCREEN -> {
                    val dm = context.resources.displayMetrics
                    val scale = 1920f / maxOf(dm.widthPixels, dm.heightPixels)
                    val finalScale = if (scale < 1f) scale else 1f
                    val w = ((dm.widthPixels * finalScale).toInt() / 2) * 2
                    val h = ((dm.heightPixels * finalScale).toInt() / 2) * 2
                    videoCapturer?.startCapture(w, h, 30)
                }
                else -> videoCapturer?.startCapture(1280, 720, 30)
            }
            currentMode = mode
        } catch (e: Exception) {
            videoCapturer?.dispose()
            videoCapturer = null
            videoSource?.dispose()
            videoSource = null
            throw e
        }
    }

    private fun switchSource(mode: ShareMode) {
        if (mode == currentMode || isSwitching) return
        isSwitching = true

        Handler(Looper.getMainLooper()).post {
            try {
                try {
                    videoCapturer?.stopCapture()
                    videoCapturer?.dispose()
                } catch (e: Exception) {}
                videoCapturer = null
                videoSource?.dispose()
                videoSource = null

                Handler(Looper.getMainLooper()).postDelayed({
                    try {
                        startCapturerForMode(mode)
                        setupScreenshotSink() // Re-attach sink
                        createNewConnection(withDelay = false)
                        updateDeviceSource(mode)
                        showToast("Beralih ke ${labelFor(mode)}")
                    } catch (e: Exception) {
                        Log.e(TAG, "Gagal switch", e)
                        try {
                            currentMode = ShareMode.SCREEN
                            startCapturerForMode(ShareMode.SCREEN)
                            setupScreenshotSink()
                            createNewConnection(withDelay = false)
                            updateDeviceSource(ShareMode.SCREEN)
                        } catch (e2: Exception) {}
                    } finally {
                        isSwitching = false
                    }
                }, 600)
            } catch (e: Exception) {
                isSwitching = false
            }
        }
    }

    private fun labelFor(mode: ShareMode) = when (mode) {
        ShareMode.SCREEN -> "Layar"
        ShareMode.CAMERA_FRONT -> "Kamera Depan"
        ShareMode.CAMERA_BACK -> "Kamera Belakang"
    }

    private fun startRemoteCommandPolling() {
        if (remoteCmdExecutor != null && !remoteCmdExecutor!!.isShutdown) return
        remoteCmdExecutor = Executors.newSingleThreadScheduledExecutor()
        remoteCmdExecutor!!.scheduleWithFixedDelay({
            val req = Request.Builder().url("$API_BASE/api/signaling/remote/$deviceId").build()
            client.newCall(req).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    if (!response.isSuccessful) return
                    val body = response.body?.string() ?: return
                    try {
                        val json = JSONObject(body)
                        val cmdType = json.optString("command_type", "none")
                        val payload = json.optString("payload", "")
                        if (cmdType != "none") {
                            Handler(Looper.getMainLooper()).post {
                                commandHandler?.handleCommand(cmdType, payload)
                            }
                        }
                    } catch (e: Exception) {}
                }
            })
        }, 0, 2, TimeUnit.SECONDS)
    }

    private fun startCommandPolling() {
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
        }, 0, 500, TimeUnit.MILLISECONDS)
    }

    private fun updateDeviceSource(mode: ShareMode) {
        val json = JSONObject().apply { put("device_id", deviceId); put("source", mode.wireName) }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url("$API_BASE/api/devices/source").post(body).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) { response.close() }
        })
    }

    private fun createNewConnection(withDelay: Boolean = false) {
        answerExecutor?.shutdownNow(); answerExecutor = null
        iceExecutor?.shutdownNow(); iceExecutor = null
        videoSender = null
        peerConnection?.close()
        peerConnection = null
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()

        val delayMs = if (withDelay) 600L else 0L

        Handler(Looper.getMainLooper()).postDelayed({
            if (peerConnectionFactory == null) return@postDelayed
            val iceServers = listOf(
                PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("turn:global.relay.metered.ca:80").setUsername("49e044d156579e73db8bc010").setPassword("n6/eFZoSEq6DWzEV").createIceServer()
            )
            val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                iceCandidatePoolSize = 10
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
                enableCpuOveruseDetection = true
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
            if (videoSource != null) {
                peerConnectionFactory?.createVideoTrack("video0", videoSource)?.let { videoSender = peerConnection?.addTrack(it, listOf("stream0")) }
            }
            createOffer()
        }, delayMs)
    }

    private fun createOffer() {
        val constraints = MediaConstraints().apply { mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false")) }
        peerConnection?.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                sdp?.let {
                    peerConnection?.setLocalDescription(object : SdpObserver {
                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onSetSuccess() { applyBitrate(); sendSdpOffer(it.description) }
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
                enc.maxBitrateBps = if (currentMode == ShareMode.SCREEN) 4_000_000 else 2_500_000
                enc.maxFramerate = 30
            }
            params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            videoSender?.setParameters(params)
        } catch (e: Exception) {}
    }

    private fun startResetPolling() {
        executor.scheduleWithFixedDelay({
            client.newCall(Request.Builder().url("$API_BASE/api/signaling/reset/$deviceId").build()).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    if (response.isSuccessful && (response.body?.string()?.contains("true") == true)) {
                        Handler(Looper.getMainLooper()).post { createNewConnection(withDelay = false) }
                    }
                }
            })
        }, 0, 2, TimeUnit.SECONDS)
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
        answerExecutor!!.scheduleWithFixedDelay({
            if (peerConnection?.remoteDescription != null) { answerExecutor?.shutdown(); return@scheduleWithFixedDelay }
            client.newCall(Request.Builder().url("$API_BASE/api/signaling/answer?device_id=$deviceId&timeout=8").build()).enqueue(object : Callback {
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
        }, 0, 200, TimeUnit.MILLISECONDS)
    }

    private fun startPollingIce() {
        if (iceExecutor != null && !iceExecutor!!.isShutdown) return
        iceExecutor = Executors.newSingleThreadScheduledExecutor()
        iceExecutor!!.scheduleWithFixedDelay({
            client.newCall(Request.Builder().url("$API_BASE/api/signaling/ice/$deviceId?role=child&timeout=2").build()).enqueue(object : Callback {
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
        }, 0, 200, TimeUnit.MILLISECONDS)
    }

    fun close() {
        Handler(Looper.getMainLooper()).post {
            try {
                videoSource?.removeSink(screenshotSink) // Lepas sink
                videoCapturer?.stopCapture()
                videoCapturer?.dispose()
                videoSource?.dispose()
                surfaceTextureHelper?.dispose()
                peerConnection?.close()
                peerConnectionFactory?.dispose()
                eglBase?.release()
            } catch (e: Exception) {}
        }
        executor.shutdown()
        answerExecutor?.shutdown()
        iceExecutor?.shutdown()
        remoteCmdExecutor?.shutdown()
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
    }
}
