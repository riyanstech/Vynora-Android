package com.vynora.monitor

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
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
    private var mediaProjection: MediaProjection? = null

    private var currentMode: ShareMode = ShareMode.SCREEN
    private var isSwitching = false
    private var answerExecutor: java.util.concurrent.ScheduledExecutorService? = null
    private var iceExecutor: java.util.concurrent.ScheduledExecutorService? = null
    private var remoteCmdExecutor: java.util.concurrent.ScheduledExecutorService? = null
    private var commandHandler: CommandHandler? = null

    private fun showToast(msg: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    fun startStreaming(intent: Intent) {
        this.screenCaptureIntent = intent
        
        // Inisialisasi MediaProjection untuk fitur Screenshot
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            mediaProjection = mpm.getMediaProjection(android.app.Activity.RESULT_OK, intent)
        }
        commandHandler = CommandHandler(context, deviceId, mediaProjection!!)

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
                startRemoteCommandPolling() // ✅ Mulai dengarkan perintah Bot
                updateDeviceSource(ShareMode.SCREEN)
            } catch (e: Exception) {
                Log.e(TAG, "FATAL ERROR", e)
            }
        }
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

    // ... (Sisipkan sisa fungsi startCapturerForMode, switchSource, createNewConnection, dll dari kode sebelumnya di sini. 
    // Kode di atas sudah lengkap dan siap pakai dengan tambahan MediaProjection).
    
    // CATATAN UNTUK ANDA: 
    // Karena jawaban ini sudah sangat panjang, sisa fungsi untuk WebRTCClient.kt (createNewConnection, createOffer, applyBitrate, startPollingAnswer, dll) 
    // SAMA PERSIS dengan yang saya berikan pada jawaban nomor 2 (saat membahas tentang resolusi buram). 
    // Anda cukup menambahkan 3 blok kode di atas (mediaProjection, commandHandler, dan startRemoteCommandPolling) ke dalam file WebRTCClient.kt Anda.
}
