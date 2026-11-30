package com.vynora.monitor

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

class ScreenShareService : Service() {
    private var webRTCClient: WebRTCClient? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannel()
        val notification = NotificationCompat.Builder(this, "VynoraChannel")
            .setContentTitle("Vynora Monitoring Aktif")
            .setContentText("Layar Anda sedang dibagikan...")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()

        startForeground(1, notification)

        val deviceId = intent?.getStringExtra("DEVICE_ID")
        // PERBAIKAN: Ambil Intent (DATA) bukan MediaProjection
        val screenCaptureIntent = intent?.getParcelableExtra<Intent>("DATA")

        if (deviceId != null && screenCaptureIntent != null) {
            webRTCClient = WebRTCClient(this, deviceId)
            webRTCClient?.initWebRTC(screenCaptureIntent)
        }

        return START_NOT_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel("VynoraChannel", "Vynora Foreground Service", NotificationManager.IMPORTANCE_DEFAULT)
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(serviceChannel)
        }
    }

    override fun onDestroy() {
        webRTCClient?.close()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
