package com.tharunbirla.librecuts.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.tharunbirla.librecuts.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

class ProxyGenerationService : Service() {

    private val TAG = "ProxyGenerationService"
    private val CHANNEL_ID = "ProxyChannel"
    private val NOTIFICATION_ID = 1002

    private val serviceJob = Job()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)
    private lateinit var ffmpegEngine: FFmpegRenderEngine

    companion object {
        const val ACTION_PROXY_GENERATED = "com.tharunbirla.librecuts.ACTION_PROXY_GENERATED"
        const val ACTION_PROXY_FAILED = "com.tharunbirla.librecuts.ACTION_PROXY_FAILED"

        const val EXTRA_SOURCE_URI = "extra_source_uri"
        const val EXTRA_PROXY_URI = "extra_proxy_uri"
        const val EXTRA_DEPENDENCY_ID = "extra_dependency_id"
        const val EXTRA_ERROR = "extra_error"

        // Optional profile metadata (clamped up to 8K max)
        const val EXTRA_PROXY_WIDTH = "extra_proxy_width"
        const val EXTRA_PROXY_HEIGHT = "extra_proxy_height"
        const val EXTRA_PROXY_FPS = "extra_proxy_fps"

        const val MAX_WIDTH = 7680
        const val MAX_HEIGHT = 4320
    }

    private fun fpsTierLabel(fps: Int): String = when {
        fps >= 512 -> "Extreme FPS ($fps)"
        fps >= 120 -> "High FPS ($fps)"
        fps > 0 -> "Standard FPS ($fps)"
        else -> "Auto FPS"
    }

    private fun formatProxyProfile(width: Int, height: Int, fps: Int): String {
        val w = if (width > 0) width.coerceAtMost(MAX_WIDTH) else MAX_WIDTH
        val h = if (height > 0) height.coerceAtMost(MAX_HEIGHT) else MAX_HEIGHT
        return "${w}x${h} • ${fpsTierLabel(fps)}"
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        ffmpegEngine = FFmpegRenderEngine(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val sourceUriStr = intent.getStringExtra(EXTRA_SOURCE_URI) ?: run {
            stopSelf()
            return START_NOT_STICKY
        }
        val sourceUri = Uri.parse(sourceUriStr)
        val dependencyId = intent.getStringExtra(EXTRA_DEPENDENCY_ID) ?: run {
            stopSelf()
            return START_NOT_STICKY
        }

        val targetWidth = intent.getIntExtra(EXTRA_PROXY_WIDTH, 0)
        val targetHeight = intent.getIntExtra(EXTRA_PROXY_HEIGHT, 0)
        val targetFps = intent.getIntExtra(EXTRA_PROXY_FPS, 0)
        val profileLabel = formatProxyProfile(targetWidth, targetHeight, targetFps)

        val cacheDir = File(cacheDir, "proxies")
        if (!cacheDir.exists()) cacheDir.mkdirs()

        val proxyFileName = "proxy_${System.currentTimeMillis()}.mp4"
        val proxyFile = File(cacheDir, proxyFileName)

        startForeground(NOTIFICATION_ID, buildNotification("Generating proxy ($profileLabel)..."))

        serviceScope.launch {
            try {
                val sourcePath = getSafPath(sourceUri)

                val result = ffmpegEngine.generateScrubProxy(
                    sourceFilePath = sourcePath,
                    outputFilePath = proxyFile.absolutePath
                )

                when (result) {
                    is FFmpegRenderEngine.RenderResult.Success -> {
                        val proxyUri = Uri.fromFile(proxyFile)
                        Log.d(TAG, "Proxy generated successfully: $proxyUri ($profileLabel)")
                        broadcastSuccess(sourceUriStr, proxyUri.toString(), dependencyId)
                    }
                    is FFmpegRenderEngine.RenderResult.Failure -> {
                        Log.e(TAG, "Proxy generation failed: ${result.error}")
                        if (proxyFile.exists()) proxyFile.delete()
                        broadcastFailure(sourceUriStr, dependencyId, result.error)
                    }
                    is FFmpegRenderEngine.RenderResult.Cancelled -> {
                        Log.w(TAG, "Proxy generation cancelled")
                        if (proxyFile.exists()) proxyFile.delete()
                        broadcastFailure(sourceUriStr, dependencyId, "Proxy generation cancelled")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Proxy generation exception", e)
                if (proxyFile.exists()) proxyFile.delete()
                broadcastFailure(sourceUriStr, dependencyId, e.message ?: "Unknown proxy error")
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }

        return START_NOT_STICKY
    }

    private fun getSafPath(uri: Uri): String {
        return if (uri.scheme == "content") {
            try {
                com.antonkarpenko.ffmpegkit.FFmpegKitConfig.getSafParameterForRead(this, uri)
            } catch (e: Exception) {
                uri.toString()
            }
        } else {
            uri.path ?: uri.toString()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Proxy Generation",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LibreCuts")
            .setContentText(title)
            .setSmallIcon(R.drawable.ic_save_24)
            .setProgress(0, 0, true)
            .setOngoing(true)
            .build()
    }

    private fun broadcastSuccess(sourceUriStr: String, proxyUriStr: String, dependencyId: String) {
        val intent = Intent(ACTION_PROXY_GENERATED).apply {
            putExtra(EXTRA_SOURCE_URI, sourceUriStr)
            putExtra(EXTRA_PROXY_URI, proxyUriStr)
            putExtra(EXTRA_DEPENDENCY_ID, dependencyId)
        }
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
    }

    private fun broadcastFailure(sourceUriStr: String, dependencyId: String, error: String) {
        val intent = Intent(ACTION_PROXY_FAILED).apply {
            putExtra(EXTRA_SOURCE_URI, sourceUriStr)
            putExtra(EXTRA_DEPENDENCY_ID, dependencyId)
            putExtra(EXTRA_ERROR, error)
        }
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        serviceJob.cancel()
    }
}
