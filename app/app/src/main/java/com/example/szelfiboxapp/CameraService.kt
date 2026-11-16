package com.example.szelfiboxapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService

object ServiceStatus {
    @Volatile var client = "host: not connected"
    @Volatile var preview = "preview: idle (streams only while a host is connected)"
    @Volatile var still = "still: none yet"
    @Volatile var onChange: (() -> Unit)? = null

    fun text() = "$client\n$preview\n$still\n" +
        "host setup: adb forward tcp:${Config.PORT} tcp:${Config.PORT}"

    fun changed() {
        onChange?.invoke()
    }
}

class CameraService : LifecycleService() {

    private lateinit var server: CameraServer
    private lateinit var engine: CameraEngine
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        ServiceStatus.client = "host: not connected"
        ServiceStatus.preview = "preview: idle (streams only while a host is connected)"

        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        )

        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "szelfibox:camera")
            .apply { acquire() }

        server = CameraServer(
            port = Config.PORT,
            helloJson = { engine.helloJson() },
            onTakePhoto = { id -> engine.takePhoto(id) },
            onClientChanged = { connected ->
                ServiceStatus.client = if (connected) "host: CONNECTED" else "host: not connected"
                ServiceStatus.changed()
            },
        )
        engine = CameraEngine(
            context = this,
            owner = this,
            server = server,
            onPreviewStats = { fps, kb ->
                ServiceStatus.preview = "preview: %.1f fps, %d KB/frame".format(fps, kb)
                ServiceStatus.changed()
            },
            onStill = {
                ServiceStatus.still = it
                ServiceStatus.changed()
            },
        )
        server.start()
        engine.start()
    }

    fun takePhoto(requestId: Int) = engine.takePhoto(requestId)

    override fun onDestroy() {
        instance = null
        server.stop()
        engine.shutdown()
        wakeLock?.release()
        ServiceStatus.client = "service stopped"
        ServiceStatus.changed()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Camera server", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Camera server running")
            .setContentText("Streaming to the host over USB")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "camera_server"
        private const val NOTIF_ID = 1

        @Volatile var instance: CameraService? = null
    }
}
