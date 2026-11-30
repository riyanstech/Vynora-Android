package com.vynora.monitor

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.webrtc.*
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class WebRTCClient(private val context: Context, private val deviceId: String) {
    private val TAG = "VYNORA_CAMERA"
    private val API_BASE = "https://vynora-shadow.vercel.app"
    private val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
    
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var videoCapturer: CameraVideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var eglBase: EglBase? = null
    private var peerConnection: PeerConnection? = null
    private var answerExecutor: java.util.concurrent.ScheduledExecutorService? = null
    private var iceExecutor: java.util.concurrent.ScheduledExecutorService? = null

    private fun showToast(msg: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    fun startCameraStreaming() {
        Handler(Looper.getMainLooper()).post {
            try {
                Log.d(TAG, "Inisialisasi WebRTC & Kamera...")
                PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
                eglBase = EglBase.create()
                val encoderFactory = DefaultVideoEncoderFactory(eglBase!!.eglBaseContext, true, true)
                val decoderFactory = DefaultVideoDecoderFactory(eglBase!!.eglBaseContext)
                
                peerConnectionFactory = PeerConnectionFactory.builder()
                    .setVideoEncoderFactory(encoderFactory)
                    .setVideoDecoderFactory(decoderFactory)
                    .createPeerConnectionFactory()

                // INISIALISASI KAMERA
                val cameraEnumerator = Camera2Enumerator(context)
                val deviceNames = cameraEnumerator.deviceNames
                var selectedCamera: CameraVideoCapturer? = null

                // Prioritaskan kamera depan
                for (deviceName in deviceNames) {
                    if (cameraEnumerator.isFrontFacing(deviceName)) {
                        selectedCamera = cameraEnumerator.createCapturer(deviceName, null)
                        Log.d(TAG, "Menggunakan kamera depan: $deviceName")
                        break
                    }
                }
                
                // Jika tidak ada kamera depan, gunakan kamera pertama yang tersedia (biasanya belakang)
                if (selectedCamera == null && deviceNames.isNotEmpty()) {
                    selectedCamera = cameraEnumerator.createCapturer(deviceNames[0], null)
                    Log.d(TAG, "Menggunakan kamera default: ${deviceNames[0]}")
                }

                if (selectedCamera == null) {
                    throw Exception("Tidak ada kamera yang terdeteksi di perangkat ini.")
                }

                videoCapturer = selectedCamera
                surfaceTextureHelper = SurfaceTextureHelper.create("CaptureThread", eglBase!!.eglBaseContext)
                videoSource = peerConnectionFactory?.createVideoSource(false)
                videoCapturer?.initialize(surfaceTextureHelper, context, videoSource?.capturerObserver)
                
                // Mulai tangkap gambar (Resolusi 720p)
                videoCapturer?.startCapture(720, 1280, 30)

                createNewConnection()
                startResetPolling()
                showToast("Kamera Aktif. Menunggu Orang Tua...")
            } catch (e: Exception) {
                Log.e(TAG, "FATAL ERROR Gagal memulai Kamera", e)
                showToast("Gagal kamera: ${e.message}")
            }
        }
    }

    private fun createNewConnection() {
        peerConnection?.close()
        peerConnection = null

        // KONFIGURASI TURN SERVER METERED (Berdasarkan kredensial Anda)
        val iceServers = listOf(
            PeerConnection.IceServer.builder("stun:stun.relay.metered.ca:80").createIceServer(),
            PeerConnection.IceServer.builder("turn:global.relay.metered.ca:80")
                .setUsername("49e044d156579e73db8bc010")
                .setPassword("n6/eFZoSEq6DWzEV")
                .createIceServer(),
            PeerConnection.IceServer.builder("turn:global.relay.metered.ca:80?transport=tcp")
                .setUsername("49e044d156579e73db8bc010")
                .setPassword("n6/eFZoSEq6DWzEV")
                .createIceServer(),
            PeerConnection.IceServer.builder("turn:global.relay.metered.ca:443")
                .setUsername("49e044d156579e73db8bc010")
                .setPassword("n6/eFZoSEq6DWzEV")
                .createIceServer(),
            PeerConnection.IceServer.builder("turns:global.relay.metered.ca:443?transport=tcp")
                .setUsername("49e044d156579e73db8bc010")
                .setPassword("n6/eFZoSEq6DWzEV")
                .createIceServer()
        )
        
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers)
        rtcConfig.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN

        peerConnection = peerConnectionFactory?.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate?) {
                candidate?.let { sendIceCandidate(it) }
            }
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                Log.d(TAG, "ICE State: $state")
                if (state == PeerConnection.IceConnectionState.CONNECTED) {
                    showToast("✅ Terhubung ke Orang Tua!")
                } else if (state == PeerConnection.IceConnectionState.FAILED) {
                    showToast("❌ Koneksi Gagal. Jaringan memblokir.")
                }
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
        })

        val newVideoTrack = peerConnectionFactory?.createVideoTrack("video0", videoSource)
        newVideoTrack?.let { 
            peerConnection?.addTrack(it, listOf("stream0"))
        }
        
        createOffer()
    }

    private fun startResetPolling() {
        executor.scheduleWithFixedDelay({
            val request = Request.Builder().url("$API_BASE/api/signaling/reset/$deviceId").build()
            client.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    if (response.isSuccessful) {
                        val body = response.body?.string()
                        if (body != null && JSONObject(body).getBoolean("reset")) {
                            Log.d(TAG, "Reset diterima! Koneksi ulang...")
                            Handler(Looper.getMainLooper()).post {
                                answerExecutor?.shutdown()
                                iceExecutor?.shutdown()
                                createNewConnection()
                            }
                        }
                    }
                }
            })
        }, 0, 3, TimeUnit.SECONDS)
    }

    private fun createOffer() {
        val sdpMediaConstraints = MediaConstraints()
        sdpMediaConstraints.mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        sdpMediaConstraints.mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true")) // Opsional: jika ingin suara

        peerConnection?.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                sdp?.let {
                    peerConnection?.setLocalDescription(SimpleSdpObserver(), it)
                    sendSdpOffer(it.description)
                }
            }
            override fun onCreateFailure(error: String?) { 
                Log.e(TAG, "Gagal buat Offer: $error")
            }
            override fun onSetSuccess() {}
            override fun onSetFailure(error: String?) {}
        }, sdpMediaConstraints)
    }

    private fun sendSdpOffer(sdp: String) {
        val json = JSONObject().apply {
            put("device_id", deviceId)
            put("sdp", sdp)
        }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("$API_BASE/api/signaling/offer").post(body).build()
        
        client.newCall(request).enqueue(object : Callback {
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
            put("device_id", deviceId)
            put("role", "child")
            put("candidate", JSONObject().apply {
                put("candidate", candidate.sdp)
                put("sdpMid", candidate.sdpMid)
                put("sdpMLineIndex", candidate.sdpMLineIndex)
            })
        }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("$API_BASE/api/signaling/ice").post(body).build()
        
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
            
            val request = Request.Builder().url("$API_BASE/api/signaling/answer?device_id=$deviceId").build()
            client.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    if (response.isSuccessful) {
                        val bodyStr = response.body?.string()
                        if (!bodyStr.isNullOrEmpty()) {
                            try {
                                val answerSdp = JSONObject(bodyStr).getString("sdp")
                                val answer = SessionDescription(SessionDescription.Type.ANSWER, answerSdp)
                                
                                Handler(Looper.getMainLooper()).post {
                                    peerConnection?.setRemoteDescription(SimpleSdpObserver(), answer)
                                }
                                answerExecutor?.shutdown()
                            } catch (e: Exception) {}
                        }
                    }
                }
            })
        }, 0, 2, TimeUnit.SECONDS)
    }

    private fun startPollingIce() {
        if (iceExecutor != null && !iceExecutor!!.isShutdown) return
        iceExecutor = Executors.newSingleThreadScheduledExecutor()
        iceExecutor!!.scheduleWithFixedDelay({
            val request = Request.Builder().url("$API_BASE/api/signaling/ice/$deviceId?role=child").build()
            client.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    if (response.isSuccessful) {
                        val bodyStr = response.body?.string() ?: return
                        try {
                            val candidates = JSONObject(bodyStr).getJSONArray("candidates")
                            for (i in 0 until candidates.length()) {
                                val c = candidates.getJSONObject(i)
                                val ice = IceCandidate(c.getString("sdpMid"), c.getInt("sdpMLineIndex"), c.getString("candidate"))
                                Handler(Looper.getMainLooper()).post {
                                    peerConnection?.addIceCandidate(ice)
                                }
                            }
                        } catch (e: Exception) {}
                    }
                }
            })
        }, 0, 2, TimeUnit.SECONDS)
    }

    fun close() {
        Handler(Looper.getMainLooper()).post {
            videoCapturer?.stopCapture()
            videoCapturer?.dispose()
            surfaceTextureHelper?.dispose()
            peerConnection?.close()
            peerConnectionFactory?.dispose()
        }
        executor.shutdown()
        answerExecutor?.shutdown()
        iceExecutor?.shutdown()
    }

    private class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(p0: String?) {}
        override fun onSetFailure(p0: String?) {}
    }
}
