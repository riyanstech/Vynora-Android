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

class CameraService : Service() {
    private var webRTCClient: WebRTCClient? = null
    private val API_BASE = "https://vynora-shadow.vercel.app"
    private var currentDeviceId: String? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannel()
        val notification = NotificationCompat.Builder(this, "VynoraCameraChannel")
            .setContentTitle("Vynora Kamera Aktif")
            .setContentText("Kamera perangkat sedang disiarkan secara langsung...")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()

        startForeground(1, notification)

        currentDeviceId = intent?.getStringExtra("DEVICE_ID")

        if (currentDeviceId != null) {
            updateStatus("online")
            
            if (webRTCClient == null) {
                webRTCClient = WebRTCClient(this, currentDeviceId!!)
                webRTCClient?.startCameraStreaming()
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
        val request = Request.Builder().url("$API_BASE/api/devices/status").post(body).build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) { response.close() }
        })
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(
                "VynoraCameraChannel", 
                "Vynora Camera Foreground Service", 
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(serviceChannel)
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
