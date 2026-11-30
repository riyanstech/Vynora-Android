package com.vynora.monitor

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

class MainActivity : AppCompatActivity() {

    private val API_BASE = "https://vynora-shadow.vercel.app"
    private var deviceId: String? = null
    private lateinit var statusText: TextView
    private lateinit var btnStartCamera: Button

    private val barcodeLauncher = registerForActivityResult(ScanContract()) { result ->
        if (result.contents != null) prosesHasilScan(result.contents)
    }

    private val requestCameraPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
        if (isGranted) {
            startCameraService()
        } else {
            Toast.makeText(this, "Izin kamera ditolak. Aplikasi tidak bisa berjalan.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(50, 50, 50, 50)
        }

        statusText = TextView(this).apply {
            text = "Status: Belum Terhubung\n\n1. Scan QR dari Bot Telegram"
            textSize = 16f
            setPadding(0, 0, 0, 40)
        }
        layout.addView(statusText)

        val btnScanQr = Button(this).apply {
            text = "1. Scan QR Code (Pairing)"
            setOnClickListener {
                val options = ScanOptions()
                options.setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                options.setPrompt("Scan QR Code")
                options.setBeepEnabled(false)
                barcodeLauncher.launch(options)
            }
        }
        layout.addView(btnScanQr)

        btnStartCamera = Button(this).apply {
            text = "2. Mulai Siarkan Kamera"
            isEnabled = false
            setOnClickListener {
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    startCameraService()
                } else {
                    requestCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                }
            }
        }
        layout.addView(btnStartCamera)

        setContentView(layout)
    }

    private fun startCameraService() {
        if (deviceId == null) {
            Toast.makeText(this, "Lakukan Pairing terlebih dahulu!", Toast.LENGTH_SHORT).show()
            return
        }

        val intent = Intent(this, CameraService::class.java).apply {
            putExtra("DEVICE_ID", deviceId)
        }
        
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        
        statusText.text = "✅ Status: Sedang Menyiarkan Kamera...\n(Aplikasi boleh di-minimize, kamera tetap jalan)"
    }

    private fun prosesHasilScan(url: String) {
        try {
            val token = Uri.parse(url).getQueryParameter("token") ?: return
            statusText.text = "Menghubungkan ke server...\nToken: $token"
            pairingKeServer(token)
        } catch (e: Exception) {
            statusText.text = "Error: Format QR Code salah"
        }
    }

    private fun pairingKeServer(token: String) {
        val client = OkHttpClient()
        val json = JSONObject().apply {
            put("name", "Android Camera Node")
            put("browser", "Native Service")
        }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("$API_BASE/api/pair/confirm?token=$token").post(body).build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread { statusText.text = "Gagal koneksi:\n${e.message}" }
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val responseData = response.body?.string()
                    runOnUiThread {
                        if (response.isSuccessful && responseData != null) {
                            deviceId = JSONObject(responseData).getString("device_id")
                            statusText.text = "✅ BERHASIL TERHUBUNG!\n\nDevice ID: $deviceId\n\nKlik 'Mulai Siarkan Kamera'"
                            btnStartCamera.isEnabled = true
                        } else {
                            statusText.text = "❌ Gagal Pairing. Token kadaluwarsa."
                        }
                    }
                }
            }
        })
    }
}
