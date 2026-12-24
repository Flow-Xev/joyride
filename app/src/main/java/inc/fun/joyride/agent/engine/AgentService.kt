package inc.`fun`.joyride.agent.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import inc.`fun`.joyride.R

/** Keeps the process in the foreground while the agent works inside other apps. */
class AgentService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { AgentRuntime.stop(); return START_NOT_STICKY }
        val nm = getSystemService(NotificationManager::class.java)!!
        nm.createNotificationChannel(NotificationChannel("agent", "Agent tasks", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1, Intent(this, AgentService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(this, "agent").setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle("Joyride is working").setContentText("Controlling your phone for a task. Tap to stop.")
            .setContentIntent(stop).setOngoing(true).build()
        startForeground(2, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        return START_NOT_STICKY
    }
}
