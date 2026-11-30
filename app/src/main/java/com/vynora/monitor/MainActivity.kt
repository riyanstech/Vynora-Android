package com.vynora.monitor

import android.Manifest
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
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
    private lateinit var btnStartShare: Button

    private val barcodeLauncher = registerForActivityResult(ScanContract()) { result ->
        if (result.contents != null) prosesHasilScan(result.contents)
    }

    // Launcher untuk minta izin Screen Capture
    private val screenCaptureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val intent = Intent(this, ScreenShareService::class.java).apply {
                putExtra("DEVICE_ID", deviceId)
                putExtra("RESULT_CODE", result.resultCode)
                putExtra("DATA", result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            statusText.text = "✅ Status: Sedang Berbagi Layar...\n(Silakan buka Mini App di HP Orang Tua)"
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

        val btnCamera = Button(this).apply {
            text = "1. Izinkan Kamera & Mikrofon"
            setOnClickListener {
                ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 100)
            }
        }
        layout.addView(btnCamera)

        val btnStorage = Button(this).apply {
            text = "2. Izinkan Akses Semua File"
            setOnClickListener {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
                }
            }
        }
        layout.addView(btnStorage)

        val btnScanQr = Button(this).apply {
            text = "3. Scan QR Code (Pairing)"
            setOnClickListener {
                val options = ScanOptions()
                options.setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                options.setPrompt("Scan QR Code")
                options.setBeepEnabled(false)
                barcodeLauncher.launch(options)
            }
        }
        layout.addView(btnScanQr)

        // TOMBOL BARU UNTUK SCREEN SHARING
        btnStartShare = Button(this).apply {
            text = "4. Mulai Berbagi Layar"
            isEnabled = false // Nonaktifkan sampai pairing sukses
            setOnClickListener {
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
            }
        }
        layout.addView(btnStartShare)

        setContentView(layout)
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
            put("name", "Android Native App")
            put("browser", "Native Device")
        }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("$API_BASE/api/pair/confirm?token=$token").post(body).build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread { statusText.text = "Gagal koneksi ke server:\n${e.message}" }
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val responseData = response.body?.string()
                    runOnUiThread {
                        if (response.isSuccessful && responseData != null) {
                            deviceId = JSONObject(responseData).getString("device_id")
                            statusText.text = "✅ BERHASIL TERHUBUNG!\n\nDevice ID: $deviceId\n\nSilakan klik 'Mulai Berbagi Layar'"
                            btnStartShare.isEnabled = true // Aktifkan tombol share
                        } else {
                            statusText.text = "❌ Gagal Pairing. Token mungkin kadaluwarsa."
                        }
                    }
                }
            }
        })
    }
}
