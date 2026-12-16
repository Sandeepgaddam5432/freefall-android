package dev.freefall.mobile.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import dev.freefall.mobile.FreefallApp
import dev.freefall.mobile.R
import dev.freefall.mobile.agent.AgentListener
import dev.freefall.mobile.agent.AgentState
import dev.freefall.mobile.agent.AgentStatus
import dev.freefall.mobile.ui.MainActivity
import dev.freefall.mobile.ui.VoiceActivity

/**
 * Foreground service that exists only while an agent task is active. It keeps the process alive in the
 * background and owns the notification with the always-reachable **Stop** action (plus Pause/Resume and Speak).
 */
class AgentService : Service(), AgentListener {
    private var foregroundStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val controller = FreefallApp.instance.controller
        when (intent?.action) {
            ACTION_STOP -> controller.stop("Stopped from the notification")
            ACTION_PAUSE -> if (controller.isPaused) controller.resume() else controller.pause("Paused from the notification")
        }
        ensureForeground(controller.status)
        controller.removeListener(this)
        controller.addListener(this)
        if (!controller.status.state.active) shutdown()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        FreefallApp.instance.controller.removeListener(this)
        super.onDestroy()
    }

    override fun onStatus(status: AgentStatus) {
        if (!status.state.active) {
            // Show the final state briefly in the shade, then leave foreground.
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID_DONE, build(status, ongoing = false))
            shutdown()
            return
        }
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, build(status, ongoing = true))
    }

    private fun shutdown() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        foregroundStarted = false
        stopSelf()
    }

    private fun ensureForeground(status: AgentStatus) {
        if (foregroundStarted) return
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.channel_agent), NotificationManager.IMPORTANCE_LOW))
        }
        val n = build(status, ongoing = true)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
        foregroundStarted = true
    }

    private fun build(status: AgentStatus, ongoing: Boolean): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_agent)
            .setContentTitle("Freefall: ${status.state.label}")
            .setContentText(status.message.ifBlank { status.task })
            .setStyle(Notification.BigTextStyle().bigText(status.message.ifBlank { status.task }))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (ongoing) {
            b.addAction(action("STOP", ACTION_STOP, 1))
            b.addAction(action(if (status.state == AgentState.PAUSED) "Resume" else "Pause", ACTION_PAUSE, 2))
            val speak = PendingIntent.getActivity(
                this, 3, Intent(this, VoiceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            b.addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stat_agent), "Speak", speak).build())
        } else {
            b.setAutoCancel(true)
        }
        return b.build()
    }

    private fun action(title: String, act: String, code: Int): Notification.Action {
        val pi = PendingIntent.getService(
            this, code, Intent(this, AgentService::class.java).setAction(act),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stat_agent), title, pi).build()
    }

    companion object {
        const val CHANNEL = "agent"
        const val NOTIF_ID = 4101
        const val NOTIF_ID_DONE = 4102
        const val ACTION_STOP = "dev.freefall.mobile.STOP"
        const val ACTION_PAUSE = "dev.freefall.mobile.PAUSE"

        @Suppress("unused")
        fun context(c: Context) = c.applicationContext
    }
}
