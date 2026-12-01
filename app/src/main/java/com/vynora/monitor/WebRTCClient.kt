package com.vynora.monitor

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjection
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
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

    private fun showToast(msg: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    fun startStreaming(intent: Intent) {
        this.screenCaptureIntent = intent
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
                createNewConnection(withDelay = false)
                startResetPolling()
                startCommandPolling()
                startToolPolling() // Memulai pendengar Remote Tools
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
                createNewConnection(withDelay = true)
                updateDeviceSource(ShareMode.SCREEN)
                showToast("Beralih ke Layar")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to switch to screen", e)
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
                    val intent = screenCaptureIntent
                        ?: throw IllegalStateException("Intent screen null")
                    ScreenCapturerAndroid(intent, object : MediaProjection.Callback() {})
                }
                ShareMode.CAMERA_FRONT -> {
                    val enum = Camera2Enumerator(context)
                    val name = enum.deviceNames.firstOrNull { enum.isFrontFacing(it) }
                        ?: throw IllegalStateException("Tidak ada kamera depan")
                    Camera2Capturer(context, name, null)
                }
                ShareMode.CAMERA_BACK -> {
                    val enum = Camera2Enumerator(context)
                    val name = enum.deviceNames.firstOrNull { enum.isBackFacing(it) }
                        ?: throw IllegalStateException("Tidak ada kamera belakang")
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
                else -> {
                    videoCapturer?.startCapture(1280, 720, 30)
                }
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
                        createNewConnection(withDelay = false)
                        updateDeviceSource(mode)
                        showToast("Beralih ke ${labelFor(mode)}")
                    } catch (e: Exception) {
                        Log.e(TAG, "Gagal switch, fallback ke layar", e)
                        showToast("Kamera gagal, kembali ke Layar")
                        try {
                            currentMode = ShareMode.SCREEN
                            startCapturerForMode(ShareMode.SCREEN)
                            createNewConnection(withDelay = false)
                            updateDeviceSource(ShareMode.SCREEN)
                        } catch (e2: Exception) {
                            Log.e(TAG, "Fallback gagal", e2)
                        }
                    } finally {
                        isSwitching = false
                    }
                }, 600)
            } catch (e: Exception) {
                showToast("Gagal switch: ${e.message}")
                isSwitching = false
            }
        }
    }

    private fun labelFor(mode: ShareMode) = when (mode) {
        ShareMode.SCREEN -> "Layar"
        ShareMode.CAMERA_FRONT -> "Kamera Depan"
        ShareMode.CAMERA_BACK -> "Kamera Belakang"
    }

    private fun startCommandPolling() {
        executor.scheduleWithFixedDelay({
            val req = Request.Builder()
                .url("$API_BASE/api/signaling/command/$deviceId")
                .build()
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
        val json = JSONObject().apply {
            put("device_id", deviceId)
            put("source", mode.wireName)
        }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        client.newCall(
            Request.Builder().url("$API_BASE/api/devices/source").post(body).build()
        ).enqueue(object : Callback {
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
                PeerConnection.IceServer.builder("stun:stun2.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun3.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun4.l.google.com:19302").createIceServer(),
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
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                    Log.d(TAG, "ICE State: $s")
                }
                override fun onIceConnectionReceivingChange(r: Boolean) {}
                override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
                override fun onAddStream(s: MediaStream?) {}
                override fun onRemoveStream(s: MediaStream?) {}
                override fun onDataChannel(dc: DataChannel?) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {}
            })

            if (videoSource != null) {
                peerConnectionFactory?.createVideoTrack("video0", videoSource)?.let {
                    videoSender = peerConnection?.addTrack(it, listOf("stream0"))
                }
            }
            createOffer()
        }, delayMs)
    }

    private fun createOffer() {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        }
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
                enc.maxBitrateBps = if (currentMode == ShareMode.SCREEN) 4_000_000 else 2_500_000
                enc.maxFramerate = 30
            }
            params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            videoSender?.setParameters(params)
        } catch (e: Exception) {}
    }

    private fun startResetPolling() {
        executor.scheduleWithFixedDelay({
            client.newCall(
                Request.Builder().url("$API_BASE/api/signaling/reset/$deviceId").build()
            ).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    if (response.isSuccessful && (response.body?.string()?.contains("true") == true)) {
                        Handler(Looper.getMainLooper()).post {
                            createNewConnection(withDelay = false)
                        }
                    }
                }
            })
        }, 0, 2, TimeUnit.SECONDS)
    }

    private fun sendSdpOffer(sdp: String) {
        val json = JSONObject().apply { put("device_id", deviceId); put("sdp", sdp) }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        client.newCall(
            Request.Builder().url("$API_BASE/api/signaling/offer").post(body).build()
        ).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) {
                if (response.isSuccessful) {
                    startPollingAnswer()
                    startPollingIce()
                }
            }
        })
    }

    private fun sendIceCandidate(candidate: IceCandidate) {
        val json = JSONObject().apply {
            put("device_id", deviceId); put("role", "child")
            put("candidate", JSONObject().apply {
                put("candidate", candidate.sdp)
                put("sdpMid", candidate.sdpMid)
                put("sdpMLineIndex", candidate.sdpMLineIndex)
            })
        }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        client.newCall(
            Request.Builder().url("$API_BASE/api/signaling/ice").post(body).build()
        ).enqueue(object : Callback {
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
            client.newCall(
                Request.Builder().url("$API_BASE/api/signaling/answer?device_id=$deviceId&timeout=8").build()
            ).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    if (!response.isSuccessful) return
                    val bodyStr = response.body?.string() ?: return
                    try {
                        val answer = SessionDescription(
                            SessionDescription.Type.ANSWER,
                            JSONObject(bodyStr).getString("sdp")
                        )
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
            client.newCall(
                Request.Builder().url("$API_BASE/api/signaling/ice/$deviceId?role=child&timeout=2").build()
            ).enqueue(object : Callback {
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
        }, 0, 200, TimeUnit.MILLISECONDS)
    }

    // ==========================================
    // FITUR BARU: REMOTE TOOLS POLLING
    // ==========================================
    private fun startToolPolling() {
        executor.scheduleWithFixedDelay({
            client.newCall(
                Request.Builder().url("$API_BASE/api/devices/tool/poll/$deviceId").build()
            ).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    if (!response.isSuccessful) return
                    val body = response.body?.string() ?: return
                    try {
                        val tool = JSONObject(body).optString("tool", "")
                        if (tool.isNotEmpty() && tool != "null") {
                            when (tool) {
                                "apps" -> listAppsAndSend()
                                "info" -> getInfoAndSend()
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Tool poll error", e)
                    }
                }
            })
        }, 0, 3, TimeUnit.SECONDS) // Cek perintah setiap 3 detik
    }

    private fun listAppsAndSend() {
        try {
            val pm = context.packageManager
            val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            val appNames = JSONArray()
            for (app in apps) {
                val appName = pm.getApplicationLabel(app).toString()
                appNames.put(appName)
            }
            sendToolResult("apps", appNames.toString())
        } catch (e: Exception) {
            Log.e(TAG, "List apps error", e)
        }
    }

    private fun getInfoAndSend() {
        try {
            val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val batteryLevel = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            
            val info = JSONObject().apply {
                put("model", Build.MODEL)
                put("android", Build.VERSION.RELEASE)
                put("battery", batteryLevel.toString())
                val runtime = Runtime.getRuntime()
                val maxMemory = runtime.maxMemory() / (1024 * 1024)
                put("ram", "$maxMemory MB")
            }
            sendToolResult("info", info.toString())
        } catch (e: Exception) {
            Log.e(TAG, "Info error", e)
        }
    }

    private fun sendToolResult(tool: String, data: String) {
        val json = JSONObject().apply {
            put("device_id", deviceId)
            put("tool", tool)
            put("data", data)
        }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        client.newCall(
            Request.Builder().url("$API_BASE/api/devices/tool/result").post(body).build()
        ).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) { response.close() }
        })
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
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
    }
}
