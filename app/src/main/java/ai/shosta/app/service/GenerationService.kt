package ai.shosta.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import ai.shosta.app.R

/**
 * Keeps the process (and its CPU) alive while the on-device model generates
 * an answer in the background / with the screen off.
 *
 * Why this exists: Android 11+ FREEZES cached (background) app processes —
 * every thread stops, so a generation coroutine silently pauses the moment
 * the user locks the screen, and memory pressure can kill the process
 * outright. A foreground service with an ongoing notification is the only
 * supported way to keep compute running; a partial wake lock covers the
 * screen-off-with-process-alive case (Doze/idle would otherwise suspend it).
 *
 * The service does NO work itself. The engine keeps running on the
 * ChatViewModel's coroutine exactly as before; this service exists so the
 * OS keeps that process schedulable. ChatViewModel starts it when generation
 * begins and stops it in the finally block of every generation path
 * (done / aborted / error / cleared). The notification auto-clears then.
 */
class GenerationService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val notification = buildNotification()
        startForeground(NOTIF_ID, notification)
        // CPU may sleep with the screen off even while this service runs;
        // hold a partial wake lock for the duration of the generation.
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "shosta:generation").apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Not sticky: if the process dies, generation is over; the archive
        // already holds the partial text for the next launch's restore.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { wakeLock?.release() }
        wakeLock = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Answer generation",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Shown while the on-device model is answering"
                setShowBadge(false)
            }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Shosta AI")
            .setContentText("Generating answer…")
            .setSmallIcon(R.drawable.ic_shosta_notif)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "shosta_generation"
        private const val NOTIF_ID = 4201
        /** Hard cap so a wedged session can never pin the CPU forever. */
        private const val WAKE_LOCK_TIMEOUT_MS = 4L * 60L * 60L * 1000L

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, GenerationService::class.java),
                )
            }.onFailure {
                // Not silent by design: a failed foreground-service start means
                // the OS may freeze this process once backgrounded, which is
                // exactly the failure this service exists to prevent.
                android.util.Log.w("ShostaService", "startForegroundService failed", it)
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, GenerationService::class.java)) }
        }
    }
}
