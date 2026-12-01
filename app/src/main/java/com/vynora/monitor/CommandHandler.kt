package com.vynora.monitor

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

class CommandHandler(
    private val context: Context,
    private val deviceId: String,
    private val triggerScreenshot: () -> Unit // Callback ke WebRTCClient
) {
    private val TAG = "VYNORA_CMD"

    fun handleCommand(commandType: String, payload: String) {
        when (commandType) {
            "screenshot" -> {
                Log.d(TAG, "Memicu pengambilan gambar dari Video Stream...")
                triggerScreenshot()
            }
            "list_apps" -> listApps()
            "run_app" -> runApp(payload)
            "uninstall" -> uninstallApp(payload)
            else -> Log.d(TAG, "Perintah tidak dikenal: $commandType")
        }
    }

    private fun showToast(msg: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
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
        // Anda bisa mengirim data JSON ini ke server (endpoint baru)
        Log.d(TAG, "Daftar aplikasi ditemukan: ${jsonArray.length()}")
        showToast("Berhasil memindai ${jsonArray.length()} aplikasi")
    }

    private fun runApp(packageName: String) {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } else {
            showToast("Aplikasi tidak ditemukan")
        }
    }

    private fun uninstallApp(packageName: String) {
        val intent = Intent(Intent.ACTION_DELETE)
        intent.data = Uri.parse("package:$packageName")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}
