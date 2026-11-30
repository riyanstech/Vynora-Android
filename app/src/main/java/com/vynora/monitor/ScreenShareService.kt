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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ScreenShareService : Service() {
    private var webRTCClient: WebRTCClient? = null
    private val API_BASE = "https://vynora-shadow.vercel.app"
    private var currentDeviceId: String? = null
    private var heartbeatExecutor = Executors.newSingleThreadScheduledExecutor()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannel()
        val notification = NotificationCompat.Builder(this, "VynoraChannel")
            .setContentTitle("Vynora Monitoring Aktif")
            .setContentText("Layar perangkat sedang diamankan")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()

        startForeground(1, notification)

        val newDeviceId = intent?.getStringExtra("DEVICE_ID")
        if (newDeviceId != null) currentDeviceId = newDeviceId

        val screenIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra("DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("DATA")
        }

        if (currentDeviceId != null && screenIntent != null) {
            if (webRTCClient == null) {
                updateStatus("online")
                startHeartbeat() // ✅ Jalankan detak jantung
                
                webRTCClient = WebRTCClient(this, currentDeviceId!!, screenIntent)
                webRTCClient?.startStreaming(screenIntent)
            } else {
                webRTCClient?.updateScreenIntent(screenIntent)
            }
        } else if (currentDeviceId == null) {
            stopSelf()
        }

        return START_STICKY // ✅ Ubah ke START_STICKY agar service tidak mudah mati
    }

    // ✅ Fungsi Heartbeat: Beri tahu server tiap 30 detik kalau kita masih hidup
    private fun startHeartbeat() {
        heartbeatExecutor.scheduleWithFixedDelay({
            val json = JSONObject().apply { put("device_id", currentDeviceId); put("status", "online") }
            val body = json.toString().toRequestBody("application/json".toMediaType())
            OkHttpClient().newCall(Request.Builder().url("$API_BASE/api/devices/ping").post(body).build()).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) { response.close() }
            })
        }, 0, 30, TimeUnit.SECONDS)
    }

    private fun updateStatus(status: String) {
        val json = JSONObject().apply { put("device_id", currentDeviceId); put("status", status) }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        OkHttpClient().newCall(Request.Builder().url("$API_BASE/api/devices/status").post(body).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) { response.close() }
        })
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel("VynoraChannel", "Vynora Service", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        updateStatus("offline") // ✅ Beri tahu server kalau aplikasi ditutup
        webRTCClient?.close()
        heartbeatExecutor.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
