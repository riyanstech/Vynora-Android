package com.vynora.monitor

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

class CommandHandler(
    private val context: Context,
    private val deviceId: String,
    private val mediaProjection: MediaProjection
) {
    private val API_BASE = "https://vynora-shadow.vercel.app"
    private val TAG = "VYNORA_CMD"

    fun handleCommand(commandType: String, payload: String) {
        when (commandType) {
            "screenshot" -> takeScreenshot()
            "list_apps" -> listApps()
            "run_app" -> runApp(payload)
            "uninstall" -> uninstallApp(payload)
            else -> Log.d(TAG, "Perintah tidak dikenal: $commandType")
        }
    }

    private fun takeScreenshot() {
        Log.d(TAG, "Mengambil screenshot...")
        val dm = context.resources.displayMetrics
        val width = dm.widthPixels
        val height = dm.heightPixels
        val density = dm.densityDpi

        val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        val virtualDisplay = mediaProjection.createVirtualDisplay(
            "ScreenshotDisplay", width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader.surface, null, null
        )

        Handler(Looper.getMainLooper()).postDelayed({
            val image = imageReader.acquireLatestImage()
            if (image != null) {
                val planes = image.planes
                val buffer = planes[0].buffer
                val pixelStride = planes[0].pixelStride
                val rowStride = planes[0].rowStride
                val rowPadding = rowStride - pixelStride * width
                
                val bitmap = Bitmap.createBitmap(
                    width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888
                )
                bitmap.copyPixelsFromBuffer(buffer)
                image.close()

                val croppedBitmap = Bitmap.createBitmap(bitmap, 0, 0, width, height)
                sendScreenshotToServer(croppedBitmap)
            } else {
                Log.e(TAG, "Gagal mengambil screenshot, image null")
            }
            virtualDisplay.release()
            imageReader.close()
        }, 500)
    }

    private fun sendScreenshotToServer(bitmap: Bitmap) {
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 80, baos)
        val bytes = baos.toByteArray()
        val requestBody = bytes.toRequestBody("image/jpeg".toMediaType())
        
        val request = Request.Builder()
            .url("$API_BASE/api/devices/upload_screenshot/$deviceId")
            .post(requestBody).build()
            
        OkHttpClient().newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                Log.e(TAG, "Upload screenshot gagal: ${e.message}")
            }
            override fun onResponse(call: Call, response: Response) {
                Log.d(TAG, "Screenshot berhasil diunggah: ${response.isSuccessful}")
            }
        })
    }

    private fun listApps() {
        val pm = context.packageManager
        val apps = pm.getInstalledApplications(android.content.pm.PackageManager.GET_META_DATA)
        val jsonArray = JSONArray()
        
        for (app in apps) {
            val appInfo = JSONObject()
            appInfo.put("package", app.packageName)
            appInfo.put("name", pm.getApplicationLabel(app).toString())
            jsonArray.put(appInfo)
        }
        
        // Anda bisa menambahkan endpoint API untuk menerima list aplikasi ini
        Log.d(TAG, "Daftar aplikasi ditemukan: ${jsonArray.length()}")
    }

    private fun runApp(packageName: String) {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    private fun uninstallApp(packageName: String) {
        val intent = Intent(Intent.ACTION_DELETE)
        intent.data = Uri.parse("package:$packageName")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent) 
    }
}
