package dev.padmapper.display

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.WindowManager
import dev.padmapper.util.DiagLog

/**
 * A screen size in LANDSCAPE: [width] is always the long side, [height] the short side.
 * Games run in landscape, so layouts and injection always use this orientation.
 */
data class ScreenSize(val width: Int, val height: Int) {
    init {
        require(width >= height) { "ScreenSize must be landscape ($width x $height)" }
    }

    val isValid: Boolean get() = width > 0 && height > 0

    override fun toString() = "${width}x$height"

    companion object {
        /** Landscape size from any orientation. */
        fun landscape(w: Int, h: Int) = ScreenSize(maxOf(w, h), minOf(w, h))

        /** Used only when the display cannot be read (should not happen on a phone). */
        val FALLBACK = ScreenSize(2340, 1080)
    }
}

/**
 * Reads the display size with the [WindowManager] WindowMetrics API (no deprecated
 * `Display.getRealMetrics()` / `getRealSize()`).
 *
 * - [Snapshot.maximum] (`getMaximumWindowMetrics().bounds`) is the whole logical display in its
 *   current rotation, including cutouts and system bars, and it follows One UI's
 *   "Screen resolution" setting (FHD+ / WQHD+). That is exactly the coordinate space
 *   InputManager injects touches into, so it is what layouts are resolved against.
 * - [Snapshot.current] (`getCurrentWindowMetrics().bounds`) is the area of this context's window
 *   (smaller in split screen / pop-up view). Only logged, for diagnostics.
 */
object ScreenMetrics {

    data class Snapshot(val maximum: Rect, val current: Rect) {
        /** Rotation-free size used for layouts and injection. */
        val landscape: ScreenSize get() = ScreenSize.landscape(maximum.width(), maximum.height())
        val isPortrait: Boolean get() = maximum.height() > maximum.width()
        override fun toString() =
            "display ${maximum.width()}x${maximum.height()}, window ${current.width()}x${current.height()}"
    }

    /**
     * WindowManager for [context]. Activities and window contexts (the overlay) are UI contexts
     * and are used directly. A plain Service is not, so a window context for the default display
     * is made for it (TYPE_APPLICATION_OVERLAY when "Display over other apps" is already granted,
     * which is the type the overlay uses anyway; otherwise a display context). No new permission.
     */
    fun windowManagerFor(context: Context): WindowManager {
        if (context.isUiContext) return context.getSystemService(WindowManager::class.java)
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val dc = context.createDisplayContext(display)
        val wc = if (Settings.canDrawOverlays(context)) {
            runCatching { dc.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null) }.getOrNull()
        } else null
        return (wc ?: dc).getSystemService(WindowManager::class.java)
    }

    fun read(wm: WindowManager): Snapshot =
        Snapshot(Rect(wm.maximumWindowMetrics.bounds), Rect(wm.currentWindowMetrics.bounds))

    fun read(context: Context): Snapshot = read(windowManagerFor(context))

    /** Current landscape display size, or [ScreenSize.FALLBACK] if it cannot be read. */
    fun current(context: Context): ScreenSize =
        runCatching { read(context).landscape }
            .onFailure { DiagLog.e("Cannot read window metrics; assuming ${ScreenSize.FALLBACK}", it) }
            .getOrNull()
            ?.takeIf { it.isValid }
            ?: ScreenSize.FALLBACK
}

/**
 * Caches the landscape screen size and refreshes it automatically when the display changes:
 * rotation, a One UI resolution switch (FHD+ <-> WQHD+), a game forcing landscape, or a fold.
 * Listeners run on the main thread and only when the landscape size actually changed
 * (a plain rotation keeps the same landscape size, so layouts are not rebuilt for it).
 *
 * Uses only DisplayManager callbacks and configuration changes: no permission is needed.
 */
class ScreenMonitor(context: Context) {

    private val app = context.applicationContext
    private val uiContext: Context = context
    private val main = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<(ScreenSize) -> Unit>()
    private var wm: WindowManager? = null
    private var started = false

    @Volatile
    var size: ScreenSize = ScreenSize.FALLBACK
        private set

    @Volatile
    var snapshot: ScreenMetrics.Snapshot? = null
        private set

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) refresh()
        }
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
    }

    private val configCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) = refresh()
        @Deprecated("Deprecated in Java")
        override fun onLowMemory() = Unit
    }

    fun addListener(l: (ScreenSize) -> Unit) { listeners += l }
    fun removeListener(l: (ScreenSize) -> Unit) { listeners -= l }

    fun start(): ScreenMonitor {
        if (started) return this
        started = true
        // Keep the WindowManager of a UI / window context: its metrics follow display changes.
        // A plain display context (no overlay permission) is re-created on each read instead.
        wm = if (uiContext.isUiContext || Settings.canDrawOverlays(uiContext)) {
            runCatching { ScreenMetrics.windowManagerFor(uiContext) }.getOrNull()
        } else null
        app.getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, main)
        app.registerComponentCallbacks(configCallbacks)
        refresh(notify = false)
        DiagLog.i("Screen: ${snapshot ?: "unknown"} -> layouts resolve to $size")
        return this
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { app.getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener) }
        runCatching { app.unregisterComponentCallbacks(configCallbacks) }
        listeners.clear()
    }

    /** Re-read the metrics now. Safe to call often; listeners fire only on a real size change. */
    fun refresh(notify: Boolean = true) {
        val snap = runCatching { wm?.let(ScreenMetrics::read) ?: ScreenMetrics.read(uiContext) }
            .onFailure { DiagLog.e("Cannot read window metrics", it) }
            .getOrNull() ?: return
        snapshot = snap
        val next = snap.landscape
        if (!next.isValid || next == size) return
        val prev = size
        size = next
        if (!notify) return
        DiagLog.i("Screen resolution changed: $prev -> $next ($snap)")
        val run = { listeners.toList().forEach { l -> runCatching { l(next) }.onFailure { DiagLog.e("Screen listener failed", it) } } }
        if (Looper.myLooper() == Looper.getMainLooper()) run() else main.post(run)
    }
}
