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
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        // Membuat tampilan UI sederhana menggunakan kode (tanpa XML)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(50, 50, 50, 50)
        }

        val title = TextView(this).apply {
            text = "Vynora Monitoring App\n\nSilakan izinkan akses:"
            textSize = 18f
        }
        layout.addView(title)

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

        setContentView(layout)
    }
}