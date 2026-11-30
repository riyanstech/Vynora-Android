package com.vynora.monitor

import android.app.*
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

class ScreenShareService : Service() {
    private var webRTCClient: WebRTCClient? = null
    private val API_BASE = "https://vynora-shadow.vercel.app"
    private var currentDeviceId: String? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannel()
        val notification = NotificationCompat.Builder(this, "VynoraChannel")
            .setContentTitle("Vynora Monitoring Aktif")
            .setContentText("Layar/kamera Anda sedang bisa diakses orang tua")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()

        startForeground(1, notification)

        currentDeviceId = intent?.getStringExtra("DEVICE_ID")

        // Android 13+ butuh class-explicit parcelable
        val screenCaptureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra("DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("DATA")
        }

        if (currentDeviceId != null && screenCaptureIntent != null) {
            updateStatus("online")

            if (webRTCClient == null) {
                webRTCClient = WebRTCClient(this, currentDeviceId!!)
                webRTCClient?.startStreaming(screenCaptureIntent)
            }
        } else {
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun updateStatus(status: String) {
        val client = OkHttpClient()
        val json = JSONObject().apply {
            put("device_id", currentDeviceId)
            put("status", status)
        }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url("$API_BASE/api/devices/status")
            .post(body).build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) { response.close() }
        })
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "VynoraChannel",
                "Vynora Foreground Service",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        if (currentDeviceId != null) {
            updateStatus("offline")
        }
        webRTCClient?.close()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
