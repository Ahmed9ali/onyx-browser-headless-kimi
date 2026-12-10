package com.onyx.browser.automation.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat

/**
 * Keeps the app's process alive while background sessions run (Android may otherwise stop a backgrounded app within minutes).
 * What it does NOT do: it does not make a WebView render faster in the background - Chromium may still throttle timers of a page
 * that is not on screen - and on Android 15 a data-sync foreground service is cut off after about six hours.
 */
class AutomationBackgroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val running = intent?.getIntExtra(EXTRA_RUNNING, 1) ?: 1
        val notification = buildNotification(running)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(running: Int): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Automation sessions", NotificationManager.IMPORTANCE_LOW))
        }
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val pending = launch?.let { PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return builder
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Automation running")
            .setContentText(if (running == 1) "1 script is running in the background" else "$running scripts are running in the background")
            .setOngoing(true)
            .setContentIntent(pending)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "automation_sessions"
        private const val NOTIFICATION_ID = 4711
        private const val EXTRA_RUNNING = "running"

        /** Starts / updates the service while [running] > 0 and stops it when it reaches 0. */
        fun sync(context: Context, running: Int) {
            val app = context.applicationContext
            val intent = Intent(app, AutomationBackgroundService::class.java)
            if (running > 0) {
                try { ContextCompat.startForegroundService(app, intent.putExtra(EXTRA_RUNNING, running)) } catch (_: Exception) { }
            } else {
                try { app.stopService(intent) } catch (_: Exception) { }
            }
        }
    }
}
