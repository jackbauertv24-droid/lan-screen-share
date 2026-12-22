package app.lanscreenshare

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import app.lanscreenshare.signal.Viewer

/** Keeps the session alive in the background and mirrors its state into notifications and UI. */
class ShareService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }

    // Main thread only. `session` is null before start and from the moment stopping begins,
    // which is what keeps late callbacks from re-posting a notification.
    private var session: ShareSession? = null
    private var ui = ShareUi()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> begin(intent)
            ACTION_APPROVE -> intent.data?.fragment?.let { session?.approve(it) }
            ACTION_DENY -> intent.data?.fragment?.let { session?.deny(it) }
            ACTION_DISCONNECT -> intent.data?.fragment?.let { session?.disconnect(it) }
            ACTION_STOP -> end(null)
        }
        if (session == null) stopSelf()
        return START_NOT_STICKY
    }

    private fun begin(intent: Intent) {
        createChannels()
        // Android 14+: must be in the foreground before touching MediaProjection.
        ServiceCompat.startForeground(
            this, STATUS_ID, statusNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            }
        )
        if (session != null) return
        val consent = IntentCompat.getParcelableExtra(intent, EXTRA_CONSENT, Intent::class.java) ?: return

        lateinit var created: ShareSession
        // Runs on the main thread, and only while `created` is still the current session.
        fun post(action: () -> Unit) {
            main.post { if (session === created) action() }
        }
        created = ShareSession(applicationContext, object : ShareSession.Callbacks {
            override fun onUrl(url: String) =
                post { update(ui.copy(phase = ShareUi.Phase.SHARING, url = url)) }
            override fun onViewers(viewers: List<Viewer>) = post { update(ui.copy(viewers = viewers)) }
            override fun onEnded(error: String?) = post { end(error) }
        })
        session = created
        update(ShareUi(phase = ShareUi.Phase.STARTING, code = created.code))
        created.start(consent, displaySize())
    }

    private fun end(error: String?) {
        val ending = session ?: return
        session = null
        ending.stop()
        ui.viewers.forEach { notifications.cancel(it.id, REQUEST_ID) }
        ui = ShareUi(error = error)
        ShareState.set(ui)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        end(null)
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Android 14+ reports the captured content's own size instead (see ScreenStreamer).
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) session?.resize(displaySize())
    }

    private fun displaySize(): CaptureSize {
        val size = Point()
        @Suppress("DEPRECATION")
        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(size)
        return CaptureSize.fit(size.x, size.y)
    }

    private fun update(next: ShareUi) {
        val before = ui.viewers.filter { !it.approved }.map { it.id }.toSet()
        val waiting = next.viewers.filter { !it.approved }
        ui = next
        ShareState.set(next)
        notifications.notify(STATUS_ID, statusNotification())
        (before - waiting.map { it.id }.toSet()).forEach { notifications.cancel(it, REQUEST_ID) }
        waiting.filter { it.id !in before }.forEach {
            notifications.notify(it.id, REQUEST_ID, requestNotification(it))
        }
    }

    private fun createChannels() {
        notifications.createNotificationChannel(
            NotificationChannel(STATUS_CHANNEL, "Sharing status", NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) }
        )
        notifications.createNotificationChannel(
            NotificationChannel(REQUEST_CHANNEL, "Viewing requests", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun openApp() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    private fun action(action: String, id: String? = null): PendingIntent =
        PendingIntent.getService(this, 0, command(this, action, id), PendingIntent.FLAG_IMMUTABLE)

    private fun statusNotification(): Notification {
        val watching = ui.viewers.count { it.approved }
        val text = when {
            ui.phase != ShareUi.Phase.SHARING -> "Starting…"
            ui.url.isEmpty() -> "Waiting for Wi-Fi"
            watching == 0 -> "Nobody is watching"
            watching == 1 -> "1 viewer"
            else -> "$watching viewers"
        }
        return NotificationCompat.Builder(this, STATUS_CHANNEL)
            .setSmallIcon(R.drawable.ic_share)
            .setContentTitle("Sharing your screen")
            .setContentText(text)
            .setContentIntent(openApp())
            .addAction(0, "Stop sharing", action(ACTION_STOP))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun requestNotification(viewer: Viewer): Notification {
        val allow = NotificationCompat.Action.Builder(0, "Allow", action(ACTION_APPROVE, viewer.id))
            .setAuthenticationRequired(true) // not from a locked phone
            .build()
        return NotificationCompat.Builder(this, REQUEST_CHANNEL)
            .setSmallIcon(R.drawable.ic_share)
            .setContentTitle("Allow ${viewer.address} to watch?")
            .setContentText("Only if that PC shows the number ${viewer.pin}")
            .setContentIntent(openApp())
            .addAction(allow)
            .addAction(0, "Deny", action(ACTION_DENY, viewer.id))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .build()
    }

    companion object {
        private const val STATUS_CHANNEL = "status"
        private const val REQUEST_CHANNEL = "requests"
        private const val STATUS_ID = 1
        private const val REQUEST_ID = 2

        private const val ACTION_START = "start"
        private const val ACTION_STOP = "stop"
        private const val ACTION_APPROVE = "approve"
        private const val ACTION_DENY = "deny"
        private const val ACTION_DISCONNECT = "disconnect"
        private const val EXTRA_CONSENT = "consent"

        /** The viewer id goes in the data URI so each PendingIntent is distinct. */
        private fun command(context: Context, action: String, id: String? = null) =
            Intent(context, ShareService::class.java).setAction(action)
                .apply { if (id != null) data = Uri.fromParts("viewer", action, id) }

        fun start(context: Context, resultCode: Int, consent: Intent) {
            if (resultCode != Activity.RESULT_OK) return
            context.startForegroundService(command(context, ACTION_START).putExtra(EXTRA_CONSENT, consent))
        }

        private fun send(context: Context, action: String, id: String? = null) {
            context.startService(command(context, action, id))
        }

        fun stop(context: Context) = send(context, ACTION_STOP)
        fun approve(context: Context, id: String) = send(context, ACTION_APPROVE, id)
        fun deny(context: Context, id: String) = send(context, ACTION_DENY, id)
        fun disconnect(context: Context, id: String) = send(context, ACTION_DISCONNECT, id)
    }
}
