package com.vynora.monitor

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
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

    // Launcher untuk Scan QR
    private val barcodeLauncher = registerForActivityResult(ScanContract()) { result ->
        if (result.contents == null) {
            Toast.makeText(this, "Scan dibatalkan", Toast.LENGTH_SHORT).show()
        } else {
            prosesHasilScan(result.contents)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(50, 50, 50, 50)
        }

        statusText = TextView(this).apply {
            text = "Status: Belum Terhubung\n\n1. Izinkan akses\n2. Scan QR dari Bot Telegram"
            textSize = 16f
            setPadding(0, 0, 0, 40)
        }
        layout.addView(statusText)

        val btnCamera = Button(this).apply {
            text = "1. Izinkan Kamera & Mikrofon"
            setOnClickListener {
                ActivityCompat.requestPermissions(
                    this@MainActivity,
                    arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
                    100
                )
            }
        }
        layout.addView(btnCamera)

        val btnStorage = Button(this).apply {
            text = "2. Izinkan Akses Semua File"
            setOnClickListener {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    if (!Environment.isExternalStorageManager()) {
                        val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                        intent.data = Uri.parse("package:$packageName")
                        startActivity(intent)
                    } else {
                        Toast.makeText(this@MainActivity, "Izin File sudah aktif", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        layout.addView(btnStorage)

        // TOMBOL SCAN QR BARU
        val btnScanQr = Button(this).apply {
            text = "3. Scan QR Code (Pairing)"
            setOnClickListener {
                val options = ScanOptions()
                options.setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                options.setPrompt("Arahkan kamera ke QR Code di Telegram")
                options.setCameraId(0)
                options.setBeepEnabled(false)
                options.setBarcodeImageEnabled(true)
                barcodeLauncher.launch(options)
            }
        }
        layout.addView(btnScanQr)

        setContentView(layout)
    }

    // Fungsi memproses URL hasil scan (misal: https://vynora.../device?token=ABC123)
    private fun prosesHasilScan(url: String) {
        try {
            val uri = Uri.parse(url)
            val token = uri.getQueryParameter("token")
            
            if (token == null) {
                statusText.text = "Error: QR Code tidak valid (Token tidak ditemukan)"
                return
            }

            statusText.text = "Menghubungkan ke server...\nToken: $token"
            pairingKeServer(token)

        } catch (e: Exception) {
            statusText.text = "Error: Format QR Code salah"
        }
    }

    // Fungsi mengirim token ke Vercel API
    private fun pairingKeServer(token: String) {
        val client = OkHttpClient()
        val json = JSONObject().apply {
            put("name", "Android Native App")
            put("browser", "Native Device")
        }
        
        val body = json.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url("$API_BASE/api/pair/confirm?token=$token")
            .post(body)
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread {
                    statusText.text = "Gagal koneksi ke server:\n${e.message}"
                }
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val responseData = response.body?.string()
                    runOnUiThread {
                        if (response.isSuccessful && responseData != null) {
                            val jsonRes = JSONObject(responseData)
                            deviceId = jsonRes.getString("device_id")
                            statusText.text = "✅ BERHASIL TERHUBUNG!\n\nDevice ID: $deviceId\n\n(Tahap selanjutnya: Mengirim Video Layar)"
                        } else {
                            statusText.text = "❌ Gagal Pairing. Token mungkin kadaluwarsa.\nResponse: $responseData"
                        }
                    }
                }
            }
        })
    }
}
