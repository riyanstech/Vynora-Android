package com.vynora.monitor

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textview.MaterialTextView
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private val API_BASE = "https://vynora-shadow.vercel.app"
    private var deviceId: String? = null

    private lateinit var cardStatus: MaterialCardView
    private lateinit var imgStatusIcon: ImageView
    private lateinit var tvStatusTitle: MaterialTextView
    private lateinit var tvStatusDesc: MaterialTextView
    private lateinit var tvStatusPill: TextView
    private lateinit var btnStartShare: MaterialButton
    private lateinit var btnStartBackground: MaterialButton
    private lateinit var etManualCode: EditText
    private lateinit var btnManualConnect: MaterialButton

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val barcodeLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents
        if (contents.isNullOrBlank()) {
            Toast.makeText(this, "Scan dibatalkan", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        prosesHasilScan(contents)
    }

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            val denied = permissions.filterValues { !it }.keys
            if (denied.isEmpty()) {
                Toast.makeText(this, "Izin dasar diberikan", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Beberapa izin standar ditolak.", Toast.LENGTH_LONG).show()
            }
            cekIzinTersembunyi()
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
                Toast.makeText(this, "Memulai Berbagi Layar...", Toast.LENGTH_SHORT).show()
                updateUIState("active")
            } else {
                Toast.makeText(this, "Izin berbagi layar ditolak", Toast.LENGTH_SHORT).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        cardStatus = findViewById(R.id.card_status)
        imgStatusIcon = findViewById(R.id.img_status_icon)
        tvStatusTitle = findViewById(R.id.tv_status_title)
        tvStatusDesc = findViewById(R.id.tv_status_desc)
        tvStatusPill = findViewById(R.id.tv_status_pill)
        btnStartShare = findViewById(R.id.btn_start_share)
        btnStartBackground = findViewById(R.id.btn_start_background)
        etManualCode = findViewById(R.id.et_manual_code)
        btnManualConnect = findViewById(R.id.btn_manual_connect)

        val prefs = getSharedPreferences("vynora_prefs", Context.MODE_PRIVATE)
        deviceId = prefs.getString("device_id", null)

        updateUIState(if (deviceId != null) "paired" else "unpaired")

        findViewById<AppCompatButton>(R.id.btn_permission).setOnClickListener {
            val perms = mutableListOf(
                Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.READ_SMS,
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            requestPermissionLauncher.launch(perms.toTypedArray())
        }

        findViewById<MaterialButton>(R.id.btn_scan).setOnClickListener {
            val options = ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("Arahkan kamera ke QR Code")
                setBeepEnabled(false)
                setOrientationLocked(true)
            }
            barcodeLauncher.launch(options)
        }

        // ============ TOMBOL: HUBUNGKAN DENGAN KODE MANUAL ============
        btnManualConnect.setOnClickListener {
            prosesKodeManual(etManualCode.text?.toString().orEmpty())
        }

        // Bonus: tekan "Done" di keyboard juga langsung trigger
        etManualCode.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                prosesKodeManual(etManualCode.text?.toString().orEmpty())
                true
            } else {
                false
            }
        }

        // TOMBOL: Aktifkan Latar Belakang
        btnStartBackground.setOnClickListener {
            if (deviceId == null) {
                Toast.makeText(this, "Hubungkan perangkat terlebih dahulu!", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            try {
                val intent = Intent(this, ScreenShareService::class.java).apply {
                    putExtra("DEVICE_ID", deviceId)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
                Toast.makeText(this, "Menjalankan Mode Latar Belakang...", Toast.LENGTH_SHORT).show()
                updateUIState("background")
            } catch (e: Exception) {
                Toast.makeText(this, "Gagal: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }

        // TOMBOL: Mulai Berbagi Layar
        btnStartShare.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Berikan izin kamera terlebih dahulu", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (deviceId == null) {
                Toast.makeText(this, "Hubungkan perangkat terlebih dahulu!", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
        }
    }

    private fun cekIzinTersembunyi() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                Toast.makeText(this, "LANGKAH 1: Mohon izinkan 'Akses semua file'", Toast.LENGTH_LONG).show()
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                intent.data = Uri.parse("package:$packageName")
                startActivity(intent)
                return
            }
        }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "LANGKAH 2: Mohon izinkan 'Tampil di atas aplikasi lain'", Toast.LENGTH_LONG).show()
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            startActivity(intent)
            return
        }
    }

    private fun updateUIState(state: String) {
        runOnUiThread {
            when (state) {
                "unpaired" -> {
                    cardStatus.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_red_bg))
                    cardStatus.strokeColor = ContextCompat.getColor(this, R.color.neon_red)
                    imgStatusIcon.setColorFilter(ContextCompat.getColor(this, R.color.neon_red))
                    tvStatusTitle.text = "Belum Terhubung"
                    tvStatusTitle.setTextColor(ContextCompat.getColor(this, R.color.neon_red))
                    tvStatusDesc.text = "Scan QR atau tempel link pairing"
                    tvStatusPill.visibility = android.view.View.GONE

                    btnStartBackground.isEnabled = true
                    btnStartShare.isEnabled = true
                }
                "paired" -> {
                    cardStatus.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_blue_bg))
                    cardStatus.strokeColor = ContextCompat.getColor(this, R.color.neon_blue)
                    imgStatusIcon.setColorFilter(ContextCompat.getColor(this, R.color.neon_blue))
                    tvStatusTitle.text = "Siap Digunakan"
                    tvStatusTitle.setTextColor(ContextCompat.getColor(this, R.color.text_main))
                    tvStatusDesc.text = "Pilih mode pemantauan di bawah"
                    tvStatusPill.visibility = android.view.View.GONE

                    btnStartBackground.isEnabled = true
                    btnStartShare.isEnabled = true
                }
                "background" -> {
                    cardStatus.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_green_bg))
                    cardStatus.strokeColor = ContextCompat.getColor(this, R.color.neon_green)
                    imgStatusIcon.setColorFilter(ContextCompat.getColor(this, R.color.neon_green))
                    tvStatusTitle.text = "Latar Belakang Aktif"
                    tvStatusTitle.setTextColor(ContextCompat.getColor(this, R.color.text_main))
                    tvStatusDesc.text = "ADB Shell & Terminal siap digunakan"
                    tvStatusPill.visibility = android.view.View.VISIBLE
                    tvStatusPill.text = "● Online"

                    btnStartBackground.isEnabled = false
                    btnStartShare.isEnabled = true
                }
                "active" -> {
                    cardStatus.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_green_bg))
                    cardStatus.strokeColor = ContextCompat.getColor(this, R.color.neon_green)
                    imgStatusIcon.setColorFilter(ContextCompat.getColor(this, R.color.neon_green))
                    tvStatusTitle.text = "Aktif Berbagi"
                    tvStatusTitle.setTextColor(ContextCompat.getColor(this, R.color.text_main))
                    tvStatusDesc.text = "Layar HP target sedang dipantau"
                    tvStatusPill.visibility = android.view.View.VISIBLE
                    tvStatusPill.text = "● Online"

                    btnStartBackground.isEnabled = false
                    btnStartShare.isEnabled = false
                }
            }
        }
    }

    private fun prosesHasilScan(url: String) {
        try {
            val token = Uri.parse(url).getQueryParameter("token")
            if (token.isNullOrBlank()) {
                Toast.makeText(this, "QR Code tidak mengandung token", Toast.LENGTH_LONG).show()
                return
            }
            tvStatusTitle.text = "Menghubungkan..."
            tvStatusDesc.text = "Memvalidasi token pairing..."
            pairingKeServer(token)
        } catch (e: Exception) {
            Toast.makeText(this, "Format QR Code tidak valid", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Mengekstrak token dari berbagai format input yang mungkin ditempel user:
     *  1. Token bersih        : "1F2CEB50"
     *  2. URL lengkap         : "https://vynora-shadow.vercel.app/device/?token=1F2CEB50"
     *  3. Pesan bot lengkap   : "Pindai QR Code ini...\n\nLink manual: https://...token=1F2CEB50\n\nToken berlaku 10 menit."
     *
     * Strategi:
     *  - Prioritas 1: cari pattern "token=XXXX" di mana pun dalam teks.
     *  - Prioritas 2: jika seluruh input berupa token bersih (tanpa spasi, hanya
     *    [A-Za-z0-9_-]), pakai apa adanya.
     *  - Selain itu: reject (return null).
     */
    private fun extractToken(rawInput: String): String? {
        val input = rawInput.trim()
        if (input.isEmpty()) return null

        // Prioritas 1 — cari pattern "?token=XXXX" atau "&token=XXXX"
        val tokenPattern = Regex("""[?&]token=([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
        tokenPattern.find(input)?.let { match ->
            return match.groupValues[1]
        }

        // Prioritas 2 — input bersih = token langsung
        val hasWhitespace = input.any { it.isWhitespace() }
        if (!hasWhitespace && input.matches(Regex("""[A-Za-z0-9_-]+"""))) {
            return input
        }

        return null
    }

    private fun prosesKodeManual(rawInput: String) {
        if (rawInput.isBlank()) {
            Toast.makeText(this, "Tempel link atau masukkan kode terlebih dahulu", Toast.LENGTH_SHORT).show()
            return
        }

        val token = extractToken(rawInput)
        if (token.isNullOrBlank()) {
            Toast.makeText(
                this,
                "Format tidak dikenali. Tempel link lengkap dari bot atau kode 8 karakter.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        tvStatusTitle.text = "Menghubungkan..."
        tvStatusDesc.text = "Memvalidasi kode pairing..."
        btnManualConnect.isEnabled = false
        pairingKeServer(token)
    }

    private fun pairingKeServer(token: String) {
        val json = JSONObject().apply {
            put("name", "Android Target")
            put("browser", "Native App (${Build.MODEL})")
        }
        val body = json.toString().toRequestBody(JSON_MEDIA)
        val request = Request.Builder()
            .url("$API_BASE/api/pair/confirm?token=$token")
            .post(body)
            .build()

        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Gagal terhubung ke server", Toast.LENGTH_SHORT).show()
                    btnManualConnect.isEnabled = true
                    updateUIState(if (deviceId != null) "paired" else "unpaired")
                }
            }
            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    if (resp.isSuccessful) {
                        val bodyStr = resp.body?.string()
                        if (bodyStr.isNullOrBlank()) {
                            runOnUiThread {
                                Toast.makeText(this@MainActivity, "Respons server kosong", Toast.LENGTH_SHORT).show()
                                btnManualConnect.isEnabled = true
                                updateUIState(if (deviceId != null) "paired" else "unpaired")
                            }
                            return
                        }
                        try {
                            deviceId = JSONObject(bodyStr).getString("device_id")
                            getSharedPreferences("vynora_prefs", Context.MODE_PRIVATE)
                                .edit().putString("device_id", deviceId).apply()
                            runOnUiThread {
                                Toast.makeText(this@MainActivity, "Berhasil terhubung", Toast.LENGTH_SHORT).show()
                                etManualCode.text?.clear()
                                btnManualConnect.isEnabled = true
                                updateUIState("paired")
                            }
                        } catch (e: Exception) {
                            runOnUiThread {
                                Toast.makeText(this@MainActivity, "Respons tidak valid", Toast.LENGTH_SHORT).show()
                                btnManualConnect.isEnabled = true
                                updateUIState(if (deviceId != null) "paired" else "unpaired")
                            }
                        }
                    } else {
                        runOnUiThread {
                            Toast.makeText(
                                this@MainActivity,
                                "Kode tidak valid atau sudah kedaluwarsa (>10 menit)",
                                Toast.LENGTH_LONG
                            ).show()
                            btnManualConnect.isEnabled = true
                            updateUIState(if (deviceId != null) "paired" else "unpaired")
                        }
                    }
                }
            }
        })
    }

    companion object {
        private val JSON_MEDIA = "application/json".toMediaType()
    }
}
