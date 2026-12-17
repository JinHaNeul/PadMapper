package dev.padmapper.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import dev.padmapper.R
import dev.padmapper.display.ScreenMonitor
import dev.padmapper.input.ControllerManager
import dev.padmapper.input.ControllerStateHolder
import dev.padmapper.input.Ds4HidSource
import dev.padmapper.inject.InjectorClient
import dev.padmapper.mapping.CoordinateMapper
import dev.padmapper.mapping.GyroProcessor
import dev.padmapper.mapping.LayoutTemplate
import dev.padmapper.mapping.MappingConfig
import dev.padmapper.mapping.ProfileStore
import dev.padmapper.ui.MainActivity
import dev.padmapper.util.DiagLog

/**
 * Keeps the mapper alive while a game is in front.
 *
 * One UI / Android background rules handled here:
 *  - Runs as a foreground service of type connectedDevice (the controller), falling back to
 *    specialUse when no connected-device prerequisite (Nearby devices permission or USB
 *    permission) is met, so startForeground() never throws on Android 14+.
 *  - Started from the visible activity (allowed), START_NOT_STICKY so a kill does not leave a
 *    half-configured mapper running; the UI tells the user how to exempt the app from Samsung's
 *    "sleeping apps" and battery optimization.
 */
class MapperForegroundService : Service() {

    companion object {
        const val ACTION_START = "dev.padmapper.action.START"
        const val ACTION_STOP = "dev.padmapper.action.STOP"
        const val EXTRA_PROFILE = "profile"
        const val EXTRA_MODE = "mode"
        private const val CHANNEL_ID = "mapper"
        private const val NOTIFICATION_ID = 1

        /** Shared so the diagnostics screen can show live input. */
        val stateHolder = ControllerStateHolder()

        @Volatile var running = false
            private set
        @Volatile var statusText = "Stopped"
            private set
        @Volatile var engine: MapperEngine? = null
            private set
        /** File name of the layout the mapper is running. */
        @Volatile var profileFile: String? = null
            private set

        /** Set by the overlay editor: lift all fingers and stop injecting while it is open. */
        @Volatile var injectionPaused = false
            set(value) {
                field = value
                engine?.paused = value
            }

        private val listeners = mutableSetOf<() -> Unit>()
        fun addListener(l: () -> Unit) = synchronized(listeners) { listeners += l }
        fun removeListener(l: () -> Unit) = synchronized(listeners) { listeners -= l }
        private fun notifyListeners() = synchronized(listeners) { listeners.toList() }.forEach { runCatching { it() } }

        fun start(context: Context, profile: String, mode: ControllerManager.Mode) {
            val i = Intent(context, MapperForegroundService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_PROFILE, profile)
                .putExtra(EXTRA_MODE, mode.name)
            context.startForegroundService(i)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, MapperForegroundService::class.java).setAction(ACTION_STOP))
        }
    }

    private lateinit var controllers: ControllerManager
    private val gyro = GyroProcessor()
    /** The running layout as stored: normalized 0.0-1.0, resolved to pixels for the live screen. */
    private var baseTemplate: LayoutTemplate? = null
    private var screenMonitor: ScreenMonitor? = null
    private val main = Handler(Looper.getMainLooper())

    /** Follow layout edits and the quick-switcher while running. Called on the main thread. */
    private val profileListener: (ProfileStore.Event) -> Unit = { onProfileEvent(it) }

    private fun onProfileEvent(e: ProfileStore.Event) {
        if (!running) return
        when (e) {
            is ProfileStore.Event.Saved -> {
                if (e.fileName == profileFile) applyProfile(e.fileName)
            }
            is ProfileStore.Event.ActiveChanged -> {
                if (e.fileName != profileFile) applyProfile(e.fileName)
            }
            is ProfileStore.Event.Renamed -> {
                if (e.from == profileFile) profileFile = e.to
            }
            is ProfileStore.Event.Deleted -> {
                if (e.fileName == profileFile) DiagLog.w("The running layout was deleted; it keeps running until Stop")
            }
            ProfileStore.Event.ListChanged -> Unit
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        DiagLog.init(this)
        controllers = ControllerManager(this)
        ProfileStore.addListener(profileListener)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdown()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                goForeground("Starting…")
                val profile = intent.getStringExtra(EXTRA_PROFILE) ?: "pubg.json"
                val mode = runCatching { ControllerManager.Mode.valueOf(intent.getStringExtra(EXTRA_MODE)!!) }
                    .getOrDefault(ControllerManager.Mode.AUTO)
                startMapping(profile, mode)
            }
            else -> {
                // Restarted without an intent: nothing to resume safely.
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun goForeground(text: String) {
        // specialUse exists from Android 14, which is also when connectedDevice prerequisites are
        // enforced; on 12-13 connectedDevice is always allowed.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, buildNotification(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            return
        }
        val type = if (hasConnectedDevicePrerequisite()) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        try {
            startForeground(NOTIFICATION_ID, buildNotification(text), type)
        } catch (t: Throwable) {
            DiagLog.e("startForeground(connectedDevice) failed, retrying as specialUse", t)
            startForeground(NOTIFICATION_ID, buildNotification(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        }
    }

    private fun hasConnectedDevicePrerequisite(): Boolean {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) return true
        val usb = getSystemService(UsbManager::class.java) ?: return false
        val dev = Ds4HidSource.findDs4(usb) ?: return false
        return usb.hasPermission(dev)
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, MapperForegroundService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stop).build())
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun updateStatus(text: String) {
        statusText = text
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
        notifyListeners()
    }

    private fun startMapping(profileName: String, mode: ControllerManager.Mode) {
        shutdown()
        InjectorClient.init()
        InjectorClient.refresh()

        val template = try {
            ProfileStore(this).loadTemplate(profileName)
        } catch (t: Throwable) {
            DiagLog.e("Cannot load profile $profileName", t)
            updateStatus("Profile error - see Diagnostics")
            return
        }
        val problems = template.validate()
        problems.forEach { if (it.startsWith("error")) DiagLog.e("Profile: $it") else DiagLog.w("Profile: $it") }
        if (problems.any { it.startsWith("error") }) {
            updateStatus("Profile invalid - see Diagnostics")
            return
        }
        // Read the display now and follow rotation / resolution changes while running.
        val monitor = ScreenMonitor(this).start()
        monitor.addListener { onScreenChanged() }
        screenMonitor = monitor
        baseTemplate = template
        profileFile = profileName
        val scaled = toPixels(template)

        // The overlay editor may be listening to the controller; take the input over from it.
        dev.padmapper.overlay.OverlayService.releaseListenOnlyInput()
        val source = controllers.start(mode, stateHolder, gyro)
        if (source == null) {
            updateStatus("No controller source - see Diagnostics")
            return
        }
        val e = MapperEngine(stateHolder, gyro)
        e.paused = injectionPaused
        e.start(scaled)
        engine = e
        running = true
        if (InjectorClient.service == null) DiagLog.w("Mapper running but Shizuku injection is not ready yet (${InjectorClient.status})")
        updateStatus("${template.name}: ${source.description}")
    }

    /** Switch the running mapper to another (or a just-saved) layout without restarting it. */
    private fun applyProfile(fileName: String) {
        val t = try {
            ProfileStore(this).loadTemplate(fileName)
        } catch (t: Throwable) {
            DiagLog.e("Cannot load layout $fileName; keeping the current one", t)
            return
        }
        val problems = t.validate()
        if (problems.any { it.startsWith("error") }) {
            problems.forEach { DiagLog.e("Layout $fileName: $it") }
            return
        }
        baseTemplate = t
        profileFile = fileName
        engine?.updateConfig(toPixels(t))
        DiagLog.i("Mapper now uses layout '${t.name}'")
        updateStatus("${t.name}: ${controllers.active?.description ?: "no controller"}")
    }

    /**
     * Injection-time scaling: the normalized template -> pixels of the live landscape display
     * (WindowMetrics, cached and refreshed by [ScreenMonitor]).
     */
    private fun toPixels(t: LayoutTemplate): MappingConfig {
        val monitor = screenMonitor
        val screen = monitor?.size ?: ProfileStore(this).screen()
        val r = CoordinateMapper.toPixels(t, screen)
        r.messages.forEach { if (it.startsWith("warning")) DiagLog.w(it) else DiagLog.i(it) }
        if (monitor?.snapshot?.isPortrait == true) {
            DiagLog.w("Display is currently portrait; coordinates assume the game is in landscape")
        }
        val errors = r.config.validate().filter { it.startsWith("error") }
        errors.forEach { DiagLog.e("Layout at $screen: $it") }
        return r.config
    }

    /** Resolution changed (FHD+ <-> WQHD+, fold, ...): re-resolve the running layout. Main thread. */
    private fun onScreenChanged() {
        if (!running) return
        baseTemplate?.let { engine?.updateConfig(toPixels(it)) }
    }

    private fun shutdown() {
        screenMonitor?.stop()
        screenMonitor = null
        engine?.stop()
        engine = null
        controllers.stop()
        stateHolder.update { it.clearInputs(); it.connected = false }
        running = false
        profileFile = null
        statusText = "Stopped"
        notifyListeners()
    }

    override fun onDestroy() {
        ProfileStore.removeListener(profileListener)
        shutdown()
        super.onDestroy()
    }
}
