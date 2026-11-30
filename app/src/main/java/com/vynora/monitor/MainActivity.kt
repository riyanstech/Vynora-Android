package com.vynora.monitor

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textview.MaterialTextView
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

    private lateinit var cardStatus: MaterialCardView
    private lateinit var tvStatusTitle: MaterialTextView
    private lateinit var tvStatusDesc: MaterialTextView
    private lateinit var imgStatusIcon: ImageView
    private lateinit var btnStartShare: MaterialButton

    private val barcodeLauncher = registerForActivityResult(ScanContract()) { result ->
        if (result.contents != null) prosesHasilScan(result.contents)
    }

    private val requestPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
        if (permissions.entries.all { it.value }) {
            Toast.makeText(this, "Izin berhasil diberikan", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Anda harus memberikan semua izin", Toast.LENGTH_LONG).show()
        }
    }

    private val screenCaptureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val intent = Intent(this, ScreenShareService::class.java).apply {
                putExtra("DEVICE_ID", deviceId)
                putExtra("DATA", result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
            updateUIState("active")
        } else {
            Toast.makeText(this, "Izin berbagi layar dibatalkan", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        cardStatus = findViewById(R.id.card_status)
        tvStatusTitle = findViewById(R.id.tv_status_title)
        tvStatusDesc = findViewById(R.id.tv_status_desc)
        imgStatusIcon = findViewById(R.id.img_status_icon)
        btnStartShare = findViewById(R.id.btn_start_share)

        findViewById<MaterialButton>(R.id.btn_permission).setOnClickListener {
            val permissions = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            requestPermissionLauncher.launch(permissions.toTypedArray())
        }

        findViewById<MaterialButton>(R.id.btn_scan).setOnClickListener {
            val options = ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("Arahkan kamera ke QR Code")
                setBeepEnabled(false)
            }
            barcodeLauncher.launch(options)
        }

        btnStartShare.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Berikan izin kamera terlebih dahulu", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
        }
        
        // Set state awal
        updateUIState("unpaired")
    }

    // Fungsi Manajemen Tampilan (State)
    private fun updateUIState(state: String) {
        runOnUiThread {
            when(state) {
                "unpaired" -> {
                    cardStatus.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_red_bg))
                    cardStatus.strokeColor = ContextCompat.getColor(this, R.color.status_red)
                    tvStatusTitle.text = "Belum Terhubung"
                    tvStatusTitle.setTextColor(ContextCompat.getColor(this, R.color.status_red))
                    tvStatusDesc.text = "Silakan ikuti langkah di bawah ini"
                    btnStartShare.isEnabled = false
                }
                "paired" -> {
                    cardStatus.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_blue_bg))
                    cardStatus.strokeColor = ContextCompat.getColor(this, R.color.status_blue)
                    tvStatusTitle.text = "Siap Berbagi"
                    tvStatusTitle.setTextColor(ContextCompat.getColor(this, R.color.status_blue))
                    tvStatusDesc.text = "Perangkat berhasil dipasangkan"
                    btnStartShare.isEnabled = true
                }
                "active" -> {
                    cardStatus.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_green_bg))
                    cardStatus.strokeColor = ContextCompat.getColor(this, R.color.status_green)
                    tvStatusTitle.text = "Aktif Berbagi"
                    tvStatusTitle.setTextColor(ContextCompat.getColor(this, R.color.status_green))
                    tvStatusDesc.text = "Layar sedang dipantau oleh orang tua"
                    btnStartShare.isEnabled = false
                    btnStartShare.text = "Sedang Berbagi..."
                }
            }
        }
    }

    private fun prosesHasilScan(url: String) {
        try {
            val token = Uri.parse(url).getQueryParameter("token") ?: return
            tvStatusTitle.text = "Menghubungkan..."
            tvStatusDesc.text = "Memproses data pairing..."
            pairingKeServer(token)
        } catch (e: Exception) {
            Toast.makeText(this, "Format QR Code tidak valid", Toast.LENGTH_SHORT).show()
        }
    }

    private fun pairingKeServer(token: String) {
        val json = JSONObject().apply {
            put("name", "Android Device")
            put("browser", "Native App (${Build.MODEL})")
        }
        val body = json.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("$API_BASE/api/pair/confirm?token=$token").post(body).build()

        OkHttpClient().newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread { Toast.makeText(this@MainActivity, "Gagal terhubung ke server", Toast.LENGTH_SHORT).show() }
            }
            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (response.isSuccessful && response.body != null) {
                        deviceId = JSONObject(response.body!!.string()).getString("device_id")
                        updateUIState("paired")
                    } else {
                        runOnUiThread { Toast.makeText(this@MainActivity, "Token tidak valid atau kadaluwarsa", Toast.LENGTH_LONG).show() }
                    }
                }
            }
        })
    }
}
