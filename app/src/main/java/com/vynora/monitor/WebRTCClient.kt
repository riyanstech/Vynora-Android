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
                startToolPolling() // Memulai pendengar perintah Remote Tools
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

    // ... (Fungsi switchSource, labelFor, startCommandPolling, updateDeviceSource tetap SAMA) ...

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

    // ... (Sisa fungsi createNewConnection, createOffer, dll tetap SAMA) ...
}
