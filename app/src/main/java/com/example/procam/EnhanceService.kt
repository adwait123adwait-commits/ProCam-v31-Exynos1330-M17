package com.example.procam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import java.io.File

/** Enhances queued photos while the app is in the background. Jobs are files, so they can resume. */
class EnhanceService : Service() {
    companion object {
        private const val CHANNEL = "enhance"

        private fun folder(ctx: Context) = File(ctx.filesDir, "pending").apply { mkdirs() }

        fun add(ctx: Context, jpeg: ByteArray, zoom: Float) {
            val temp = File(folder(ctx), "${System.currentTimeMillis()}_$zoom.tmp")
            temp.writeBytes(jpeg)
            temp.renameTo(File(temp.path.removeSuffix(".tmp") + ".job"))
            resume(ctx)
        }

        fun resume(ctx: Context) {
            if (folder(ctx).listFiles()?.none { it.name.endsWith(".job") } != false) return
            // Android can refuse a start from the background; the job then waits for the next app launch
            runCatching { ctx.startForegroundService(Intent(ctx, EnhanceService::class.java)) }
        }
    }

    private val manager by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun note(text: String, ongoing: Boolean): Notification =
        Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle(text)
            .setOngoing(ongoing)
            .build()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Photo enhancement", NotificationManager.IMPORTANCE_LOW)
        )
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        try {
            startForeground(1, note("Enhancing photo…", true), type)
        } catch (e: Exception) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        RealEsrganEngine.worker.execute {
            // Keeps the processor running with the screen off
            val lock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "procam:enhance")
            lock.acquire(30 * 60 * 1000L)
            try {
                drain()
            } finally {
                if (lock.isHeld) lock.release()
                stopSelf(startId)
            }
        }
        return START_STICKY
    }

    private fun drain() {
        val tries = getSharedPreferences("procam_jobs", MODE_PRIVATE)
        while (true) {
            val job = folder(this).listFiles()?.filter { it.name.endsWith(".job") }?.minByOrNull { it.name } ?: return
            val count = tries.getInt(job.name, 0) + 1
            tries.edit().putInt(job.name, count).commit()
            val result = try {
                check(count <= 3) { "gave up after 3 tries" }
                val zoom = job.name.removeSuffix(".job").substringAfter('_').toFloat()
                val better = RealEsrganEngine.enhance(this, job.readBytes(), zoom)
                if (better != null) { save(better); "Enhanced photo saved" } else "Photo too large to enhance"
            } catch (e: Throwable) {
                "Could not enhance photo: ${e.message}"
            }
            job.delete()
            tries.edit().remove(job.name).apply()
            manager.notify(2, note(result, false))
        }
    }

    private fun save(jpeg: ByteArray) {
        saveJpegAtomic(this, jpeg, "ProCam_${System.currentTimeMillis()}_enhanced.jpg")
    }

    /** Android 15 limits how long this kind of service may run each day. */
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()
}
