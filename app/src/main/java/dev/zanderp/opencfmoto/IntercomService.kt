package dev.zanderp.opencfmoto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat

/**
 * Keeps the intercom alive with the screen off / app in the background: a foreground service
 * (microphone + connectedDevice) that owns the [IntercomManager]. The Intercom screen is only a
 * remote control; the notification has Open mic / Stop buttons so you can talk without unlocking.
 */
class IntercomService : Service(), IntercomManager.Listener {

    private lateinit var manager: IntercomManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var openMic = false

    @Volatile private var lastStatus = "Not running"
    @Volatile private var lastRiders: List<String> = emptyList()

    override fun onCreate() {
        super.onCreate()
        IntercomLog.init(this)
        manager = IntercomManager(this, this)
        instance = this
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val code = intent.getStringExtra(EXTRA_CODE).orEmpty()
                val name = intent.getStringExtra(EXTRA_NAME).orEmpty()
                promote()
                if (!manager.isRunning) {
                    acquireWakeLock()
                    manager.windFilter = intent.getBooleanExtra(EXTRA_WIND, true)
                    manager.start(code, name, intent.getBooleanExtra(EXTRA_WIFI, false), intent.getBooleanExtra(EXTRA_ROOM, false))
                }
            }
            ACTION_TOGGLE_MIC -> {
                if (manager.isRunning) setOpenMic(!openMic)
            }
            ACTION_STOP -> stopIntercom()
            else -> if (!manager.isRunning) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (manager.isRunning) manager.stop()
        releaseWakeLock()
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ---- control used by the screen and the notification ------------------------------------

    var windFilter: Boolean
        get() = manager.windFilter
        set(v) { manager.windFilter = v }

    val isRunning get() = manager.isRunning
    val isOpenMic get() = openMic
    val status get() = lastStatus
    val riders get() = lastRiders

    fun setOpenMic(on: Boolean) {
        openMic = on
        manager.setTalking(on, voiceActivated = true)
        IntercomLog.log("OPEN MIC ${if (on) "ON" else "OFF"}")
        notify(notification())
        uiListener?.onStatus(if (on) "Open mic: everyone hears you" else lastStatus)
    }

    /** Hold-to-talk from the screen. Ignored while the open mic is latched on. */
    fun setHoldTalking(down: Boolean) {
        if (!openMic) manager.setTalking(down)
    }

    private fun stopIntercom() {
        if (manager.isRunning) manager.stop()
        openMic = false
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        uiListener?.onStatus("Stopped")
        uiListener?.onRiders(emptyList())
    }

    // ---- IntercomManager.Listener: cache for the screen and forward -------------------------

    override fun onRiders(names: List<String>) {
        lastRiders = names
        uiListener?.onRiders(names)
        if (manager.isRunning) notify(notification())
    }

    override fun onStatus(text: String) {
        lastStatus = text
        uiListener?.onStatus(text)
    }

    override fun onTalking(names: Set<String>) { uiListener?.onTalking(names) }

    // ---- foreground notification ------------------------------------------------------------

    private fun promote() {
        val n = notification()
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        try {
            startForeground(NOTIF_ID, n, type)
            IntercomLog.log("SERVICE foreground started (microphone|connectedDevice)")
        } catch (e: Exception) {
            IntercomLog.log("SERVICE startForeground FAILED: $e")
            throw e
        }
    }

    private fun notification(): Notification {
        fun svc(action: String, req: Int) = PendingIntent.getService(
            this, req, Intent(this, IntercomService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, IntercomActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val riders = lastRiders.size
        val text = (if (riders == 0) "Looking for riders…" else "$riders rider(s) connected") +
            if (openMic) " · mic OPEN" else ""
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("675Link Intercom")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .addAction(0, if (openMic) "Mute" else "Open mic", svc(ACTION_TOGGLE_MIC, 1))
            .addAction(0, "Stop", svc(ACTION_STOP, 2))
            .build()
    }

    private fun notify(n: Notification) {
        runCatching { (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, n) }
    }

    private fun createChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Intercom", NotificationManager.IMPORTANCE_LOW))
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "675Link:intercom").apply {
            setReferenceCounted(false); acquire()
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    companion object {
        const val ACTION_START = "dev.zanderp.opencfmoto.intercom.START"
        const val ACTION_STOP = "dev.zanderp.opencfmoto.intercom.STOP"
        const val ACTION_TOGGLE_MIC = "dev.zanderp.opencfmoto.intercom.TOGGLE_MIC"
        const val EXTRA_CODE = "code"
        const val EXTRA_NAME = "name"
        const val EXTRA_WIFI = "wifi"
        const val EXTRA_WIND = "wind"
        const val EXTRA_ROOM = "room"
        private const val CHANNEL_ID = "intercom"
        private const val NOTIF_ID = 6750

        @Volatile var instance: IntercomService? = null
        /** Set by the Intercom screen while it is open. */
        @Volatile var uiListener: IntercomManager.Listener? = null

        fun start(ctx: Context, code: String, name: String, wifiBoost: Boolean, windFilter: Boolean, roomTest: Boolean) {
            ctx.startForegroundService(
                Intent(ctx, IntercomService::class.java).setAction(ACTION_START)
                    .putExtra(EXTRA_CODE, code).putExtra(EXTRA_NAME, name).putExtra(EXTRA_WIFI, wifiBoost)
                    .putExtra(EXTRA_WIND, windFilter).putExtra(EXTRA_ROOM, roomTest),
            )
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, IntercomService::class.java).setAction(ACTION_STOP))
        }
    }
}
