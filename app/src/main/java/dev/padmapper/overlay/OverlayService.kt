package dev.padmapper.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.WindowManager
import android.widget.Toast
import dev.padmapper.R
import dev.padmapper.display.ScreenSize
import dev.padmapper.input.ControllerManager
import dev.padmapper.input.ControllerState
import dev.padmapper.mapping.MappingConfig
import dev.padmapper.mapping.ProfileStore
import dev.padmapper.service.MapperForegroundService
import dev.padmapper.ui.MainActivity
import dev.padmapper.util.DiagLog

/**
 * Hosts the overlay windows: the floating pill, the gameplay markers and the layout editor.
 *
 * - Only runs while "Display over other apps" (SYSTEM_ALERT_WINDOW) is granted; checked with
 *   Settings.canDrawOverlays() before starting and again on every start command.
 * - Foreground service (specialUse), not exported, so One UI does not kill the pill mid-game.
 * - Talks to the mapper only through [MapperForegroundService]'s static hooks (pause injection
 *   while editing) and to storage only through [ProfileStore] (app-private filesDir).
 * - Reads controller input only through the shared state that every [dev.padmapper.input.ControllerSource]
 *   writes, so a Phase 2 Steam Controller source works with press-to-bind unchanged.
 */
class OverlayService : Service() {

    companion object {
        private const val ACTION_STOP = "dev.padmapper.overlay.STOP"
        private const val CHANNEL_ID = "overlay"
        private const val NOTIFICATION_ID = 2
        private const val KEY_VIS = "overlay_visibility"
        private const val KEY_OPACITY = "overlay_opacity"

        @Volatile var running = false
            private set

        /** Controller source started by the editor when the mapper is not running (listen-only). */
        private var listenOnly: ControllerManager? = null

        /**
         * Called by the mapper before it starts its own controller source, so two sources never
         * fight over the accessibility routing or the USB interface.
         */
        fun releaseListenOnlyInput() {
            listenOnly?.let {
                runCatching { it.stop() }
                DiagLog.i("Editor: handed controller input over to the mapper")
            }
            listenOnly = null
        }

        fun canDraw(context: Context) = Settings.canDrawOverlays(context)

        /** Returns false if the overlay permission is missing (the caller should send the user to settings). */
        fun start(context: Context): Boolean {
            if (!canDraw(context)) return false
            context.startForegroundService(Intent(context, OverlayService::class.java))
            return true
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OverlayService::class.java))
        }
    }

    private lateinit var ui: Context
    private lateinit var wm: WindowManager
    private lateinit var store: ProfileStore
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    private var pill: FloatingPill? = null
    private var markers: MarkerLayer? = null
    private var editor: EditorOverlay? = null

    private var visibility = IconVisibility.SHOWN
    private var opacity = 0.6f

    private val profileListener: (ProfileStore.Event) -> Unit = { reloadMarkers(); renderPill() }
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) onDisplayGeometryChanged()
        }
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        DiagLog.init(this)
        store = ProfileStore(this)
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        // A window context for TYPE_APPLICATION_OVERLAY: correct metrics/configuration for the windows.
        val wc = createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        ui = ContextThemeWrapper(wc, android.R.style.Theme_DeviceDefault)
        wm = wc.getSystemService(WindowManager::class.java)
        visibility = runCatching { IconVisibility.valueOf(prefs.getString(KEY_VIS, null)!!) }.getOrDefault(IconVisibility.SHOWN)
        opacity = prefs.getFloat(KEY_OPACITY, 0.6f)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.overlay_channel_name), NotificationManager.IMPORTANCE_MIN),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
        if (intent?.action == ACTION_STOP || !canDraw(this)) {
            if (!canDraw(this)) DiagLog.w("Overlay: 'Display over other apps' is not allowed; closing the overlay")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running) {
            running = true
            ProfileStore.addListener(profileListener)
            getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, null)
            markers = MarkerLayer(ui, wm, ::displaySize)
            pill = FloatingPill(ui, wm, prefs, ::displaySize, pillActions).also { it.show() }
            reloadMarkers()
            DiagLog.i("Overlay shown (marker opacity cap ${markers?.passthroughCap})")
        }
        renderPill()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        editor?.let { MapperForegroundService.injectionPaused = false }
        editor = null
        releaseListenOnlyInput()
        pill?.remove(); pill = null
        markers?.remove(); markers = null
        if (running) {
            ProfileStore.removeListener(profileListener)
            runCatching { getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener) }
        }
        running = false
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        onDisplayGeometryChanged()
    }

    /** Landscape size the markers were last resolved for. */
    private var markerScreen: ScreenSize? = null

    private fun onDisplayGeometryChanged() {
        pill?.reposition()
        // Normalized layouts are re-resolved to pixels when the resolution changes (FHD+ <-> WQHD+).
        if (screen() != markerScreen) reloadMarkers()
        markers?.relayout()
        editor?.relayout()
    }

    /** Logical display size in its current rotation: the same space touches are injected into. */
    private fun displaySize(): Pair<Int, Int> {
        val b = wm.maximumWindowMetrics.bounds
        return b.width() to b.height()
    }

    private fun screen(): ScreenSize = displaySize().let { (w, h) -> ScreenSize.landscape(w, h) }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 3, Intent(this, OverlayService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(getString(R.string.overlay_notification_title))
            .setContentText(getString(R.string.overlay_notification_text))
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, getString(R.string.overlay_close), stop).build())
            .build()
    }

    // ------------------------------------------------------------------ state

    private fun activeConfig(): MappingConfig? = runCatching { store.load(store.active, screen().also { markerScreen = it }) }
        .onFailure { DiagLog.w("Overlay: cannot load layout ${store.active}: ${it.message}") }
        .getOrNull()

    private fun reloadMarkers() {
        markers?.setLayout(activeConfig())
        applyVisibility()
    }

    private fun applyVisibility() {
        markers?.apply(visibility, opacity, suppressed = editor != null)
        editor?.applyVisibility(visibility)
    }

    private fun renderPill() {
        val name = store.profiles().firstOrNull { it.fileName == store.active }?.displayName ?: store.active
        pill?.render(
            FloatingPill.State(
                editing = editor != null,
                visibility = visibility,
                opacity = opacity,
                maxOpacity = markers?.passthroughCap ?: 0.8f,
                profileName = name,
            ),
        )
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------------ pill actions

    private val pillActions = object : FloatingPill.Actions {
        override fun onEditToggle() {
            val e = editor
            if (e != null) e.requestDone() else openEditor()
        }

        override fun onVisibilityCycle() {
            visibility = visibility.next()
            prefs.edit().putString(KEY_VIS, visibility.name).apply()
            applyVisibility()
            renderPill()
        }

        override fun onOpacityChanged(opacity: Float) {
            this@OverlayService.opacity = opacity
            prefs.edit().putFloat(KEY_OPACITY, opacity).apply()
            if (visibility != IconVisibility.SHOWN) {
                visibility = IconVisibility.SHOWN // moving the slider means "show at this opacity"
                prefs.edit().putString(KEY_VIS, visibility.name).apply()
            }
            applyVisibility()
            renderPill()
        }

        override fun onProfilePicked(fileName: String) {
            store.active = fileName // the mapper follows ActiveChanged if it is running
        }

        override fun onCloseOverlay() {
            editor?.requestDone()
            if (editor == null) stopSelf()
        }

        override fun profiles() = store.profiles()
        override fun activeProfile() = store.active
    }

    // ------------------------------------------------------------------ editor

    private fun openEditor() {
        if (editor != null) return
        val file = store.active
        val e = try {
            EditorOverlay(ui, wm, store, ::displaySize, editorHost, file)
        } catch (t: Throwable) {
            DiagLog.e("Cannot open layout $file in the editor", t)
            toast("Cannot open ${store.active}: ${t.message}")
            return
        }
        editor = e
        // Never tap the game while the user is pressing buttons to bind them.
        MapperForegroundService.injectionPaused = true
        if (visibility == IconVisibility.HIDDEN) {
            visibility = IconVisibility.SHOWN
            prefs.edit().putString(KEY_VIS, visibility.name).apply()
        }
        e.show()
        applyVisibility()
        renderPill()
    }

    private val editorHost = object : EditorOverlay.Host {
        override fun ensureControllerInput(): Boolean {
            if (MapperForegroundService.running) return true // the mapper's source feeds the shared state
            if (listenOnly?.active != null) return true
            val mode = ControllerManager.Mode.entries.getOrElse(prefs.getInt("mode", 0)) { ControllerManager.Mode.AUTO }
            val cm = ControllerManager(this@OverlayService)
            val src = cm.start(mode, MapperForegroundService.stateHolder) { _, _, _, _ -> }
            return if (src != null) {
                listenOnly = cm
                DiagLog.i("Editor: listening to ${src.description} for press-to-bind")
                true
            } else false
        }

        override fun readController(into: ControllerState) = MapperForegroundService.stateHolder.read(into)

        override fun onEditorClosed(savedFileName: String?) {
            editor = null
            releaseListenOnlyInput()
            MapperForegroundService.injectionPaused = false
            if (savedFileName != null) toast("Layout saved")
            reloadMarkers()
            renderPill()
        }

        override fun onEditorAttached() {
            pill?.bringToFront() // keep the pill usable above the editor (Show/Hide, Done)
        }

        override fun toast(msg: String) = this@OverlayService.toast(msg)
    }
}
