package com.vynora.monitor

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.util.Log
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.webrtc.*
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class WebRTCClient(private val context: Context, private val deviceId: String) {
    private val TAG = "WebRTCClient"
    private val API_BASE = "https://vynora-shadow.vercel.app"
    private val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
    
    private val executor = Executors.newSingleThreadScheduledExecutor()
    
    // Media Components (Dibuat sekali saja)
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var videoCapturer: VideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    
    // Connection Components (Bisa di-reset)
    private var peerConnection: PeerConnection? = null

    fun startStreaming(screenCaptureIntent: Intent) {
        // 1. Inisialisasi WebRTC Factory
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
        val eglBase = EglBase.create()
        val encoderFactory = DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(eglBase.eglBaseContext)
        
        peerConnectionFactory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()

        // 2. Siapkan Screen Capturer (Hanya SEKALI)
        videoCapturer = ScreenCapturerAndroid(screenCaptureIntent, object : MediaProjection.Callback() {
            override fun onStop() { Log.d(TAG, "Screen capture stopped") }
        })
        val surfaceTextureHelper = SurfaceTextureHelper.create("CaptureThread", eglBase.eglBaseContext)
        videoSource = peerConnectionFactory?.createVideoSource(false)
        videoCapturer?.initialize(surfaceTextureHelper, context, videoSource?.capturerObserver)
        videoCapturer?.startCapture(720, 1280, 30)

        // 3. Buat Video Track (Hanya SEKALI)
        videoTrack = peerConnectionFactory?.createVideoTrack("video0", videoSource)

        // 4. Buat koneksi awal dan kirim Offer
        createNewConnection()
        
        // 5. Mulai dengarkan perintah Reset dari Mini App
        startResetPolling()
    }

    private fun createNewConnection() {
        // Bersihkan koneksi lama jika ada
        peerConnection?.close()
        peerConnection = null

        val iceServers = listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers)
        
        peerConnection = peerConnectionFactory?.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate?) {
                candidate?.let { sendIceCandidate(it) }
            }
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                Log.d(TAG, "ICE Connection State: $state")
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
        })

        // Kaitkan VideoTrack yang sudah ada ke koneksi baru
        videoTrack?.let { peerConnection?.addTrack(it, listOf("stream0")) }
        
        // Buat dan Kirim Offer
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
                            Log.d(TAG, "Perintah Reset diterima! Menyambung ulang...")
                            createNewConnection() // Cukup buat koneksi baru, video track tetap jalan
                        }
                    }
                }
            })
        }, 0, 3, TimeUnit.SECONDS)
    }

    private fun createOffer() {
        val sdpMediaConstraints = MediaConstraints()
        sdpMediaConstraints.mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        sdpMediaConstraints.mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))

        peerConnection?.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                sdp?.let {
                    peerConnection?.setLocalDescription(SimpleSdpObserver(), it)
                    sendSdpOffer(it.description)
                }
            }
            override fun onCreateFailure(error: String?) { Log.e(TAG, "Offer fail: $error") }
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
            override fun onFailure(call: Call, e: IOException) { Log.e(TAG, "Gagal kirim offer") }
            override fun onResponse(call: Call, response: Response) {
                startPollingAnswer()
                startPollingIce()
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
        val answerExecutor = Executors.newSingleThreadScheduledExecutor()
        answerExecutor.scheduleWithFixedDelay({
            // Hanya jalankan jika peerConnection belum di-set remote description
            if (peerConnection?.remoteDescription != null) return@scheduleWithFixedDelay
            
            val request = Request.Builder().url("$API_BASE/api/signaling/answer?device_id=$deviceId").build()
            client.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    if (response.isSuccessful) {
                        val bodyStr = response.body?.string()
                        if (bodyStr != null && bodyStr.isNotEmpty()) {
                            try {
                                val answerSdp = JSONObject(bodyStr).getString("sdp")
                                val answer = SessionDescription(SessionDescription.Type.ANSWER, answerSdp)
                                peerConnection?.setRemoteDescription(SimpleSdpObserver(), answer)
                                answerExecutor.shutdown() // Berhenti mencari answer
                            } catch (e: Exception) {}
                        }
                    }
                }
            })
        }, 0, 2, TimeUnit.SECONDS)
    }

    private fun startPollingIce() {
        val iceExecutor = Executors.newSingleThreadScheduledExecutor()
        iceExecutor.scheduleWithFixedDelay({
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
                                peerConnection?.addIceCandidate(ice)
                            }
                        } catch (e: Exception) {}
                    }
                }
            })
        }, 0, 2, TimeUnit.SECONDS)
    }

    fun close() {
        videoCapturer?.stopCapture()
        videoCapturer?.dispose()
        peerConnection?.close()
        peerConnectionFactory?.dispose()
        executor.shutdown()
    }

    private class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(p0: String?) {}
        override fun onSetFailure(p0: String?) {}
    }
}
