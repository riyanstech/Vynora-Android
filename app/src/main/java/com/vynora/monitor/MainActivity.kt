package com.vynora.monitor

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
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
    private lateinit var btnStartShare: Button

    private val barcodeLauncher = registerForActivityResult(ScanContract()) { result ->
        if (result.contents != null) prosesHasilScan(result.contents)
    }

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            val allGranted = permissions.entries.all { it.value }
            if (allGranted) {
                Toast.makeText(this, "✅ Semua izin diberikan", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(
                    this,
                    "⚠️ Semua izin diperlukan (terutama Kamera untuk switch source)",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    private val screenCaptureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                val intent = Intent(this, ScreenShareService::class.java).apply {
                    putExtra("DEVICE_ID", deviceId)
                    putExtra("DATA", result.data)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
                statusText.text = "✅ Status: Sedang Berbagi (Layar / Kamera)\n\n" +
                        "Device ID: $deviceId\n\n" +
                        "Orang tua bisa switch source dari Mini App."
            } else {
                statusText.text = "❌ Izin berbagi layar ditolak."
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(50, 50, 50, 50)
        }

        statusText = TextView(this).apply {
            text = "Status: Belum Terhubung\n\n" +
                    "1. Izinkan Kamera & Mikrofon\n" +
                    "2. Scan QR dari Bot Telegram\n" +
                    "3. Mulai Berbagi\n\n" +
                    "Setelah terhubung, orang tua bisa:\n" +
                    "  • Lihat layar\n" +
                    "  • Switch ke kamera depan/belakang"
            textSize = 15f
            setPadding(0, 0, 0, 40)
        }
        layout.addView(statusText)

        val btnCamera = Button(this).apply {
            text = "1. Izinkan Kamera, Mikrofon & Notifikasi"
            setOnClickListener {
                val permissions = mutableListOf(
                    Manifest.permission.CAMERA,
                    Manifest.permission.RECORD_AUDIO
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    permissions.add(Manifest.permission.POST_NOTIFICATIONS)
                }
                requestPermissionLauncher.launch(permissions.toTypedArray())
            }
        }
        layout.addView(btnCamera)

        val btnScanQr = Button(this).apply {
            text = "2. Scan QR Code (Pairing)"
            setOnClickListener {
                val options = ScanOptions().apply {
                    setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    setPrompt("Scan QR Code dari Bot Telegram")
                    setBeepEnabled(false)
                }
                barcodeLauncher.launch(options)
            }
        }
        layout.addView(btnScanQr)

        btnStartShare = Button(this).apply {
            text = "3. Mulai Berbagi"
            isEnabled = false
            setOnClickListener {
                // ⚠️ WAJIB cek izin kamera (untuk fitur switch source)
                if (ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.CAMERA
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    Toast.makeText(
                        this@MainActivity,
                        "⚠️ Berikan izin kamera terlebih dahulu (tombol #1)",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setOnClickListener
                }
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
            }
        }
        layout.addView(btnStartShare)

        setContentView(layout)
    }

    private fun prosesHasilScan(url: String) {
        try {
            val token = Uri.parse(url).getQueryParameter("token") ?: run {
                statusText.text = "❌ QR tidak valid (token tidak ditemukan)"
                return
            }
            statusText.text = "Menghubungkan ke server...\nToken: $token"
            pairingKeServer(token)
        } catch (e: Exception) {
            statusText.text = "❌ Error: Format QR Code salah\n${e.message}"
        }
    }

    private fun pairingKeServer(token: String) {
        val client = OkHttpClient()
        val json = JSONObject().apply {
            put("name", "Android Native App")
            put("browser", "Native Device (${Build.MODEL})")
        }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url("$API_BASE/api/pair/confirm?token=$token")
            .post(body).build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread { statusText.text = "❌ Gagal koneksi:\n${e.message}" }
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val responseData = response.body?.string()
                    runOnUiThread {
                        if (response.isSuccessful && responseData != null) {
                            try {
                                deviceId = JSONObject(responseData).getString("device_id")
                                statusText.text = "✅ TERHUBUNG!\n\n" +
                                        "Device ID: $deviceId\n\n" +
                                        "Klik 'Mulai Berbagi' di bawah"
                                btnStartShare.isEnabled = true
                            } catch (e: Exception) {
                                statusText.text = "❌ Response error: ${e.message}"
                            }
                        } else {
                            statusText.text = "❌ Gagal Pairing. Token kadaluwarsa."
                        }
                    }
                }
            }
        })
    }
}
