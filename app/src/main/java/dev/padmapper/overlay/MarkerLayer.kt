package dev.padmapper.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.input.InputManager
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams as LP
import dev.padmapper.mapping.MappingConfig
import dev.padmapper.util.DiagLog

/** How mapping icons are shown, in gameplay and in the editor. */
enum class IconVisibility(val label: String) {
    SHOWN("Shown"), GHOST("Ghost"), HIDDEN("Hidden");

    fun next(): IconVisibility = entries[(ordinal + 1) % entries.size]
}

/** Window parameters shared by the overlay windows. */
internal object OverlayParams {

    /** Opacity used in ghost mode. */
    const val GHOST_ALPHA = 0.18f

    fun fullScreen(touchable: Boolean): LP = LP(
        LP.MATCH_PARENT,
        LP.MATCH_PARENT,
        LP.TYPE_APPLICATION_OVERLAY,
        LP.FLAG_NOT_FOCUSABLE or LP.FLAG_LAYOUT_IN_SCREEN or LP.FLAG_LAYOUT_NO_LIMITS or
            (if (touchable) 0 else LP.FLAG_NOT_TOUCHABLE),
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        // Cover the whole panel, including the punch-hole side and any (hidden) bars, so that
        // overlay pixels line up 1:1 with the display / injection coordinates.
        layoutInDisplayCutoutMode = LP.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        fitInsetsTypes = 0
    }

    /**
     * Android 12+ blocks touches that pass through a non-touchable overlay of another app if the
     * overlay is more opaque than this (0.8 by default). A full-screen marker window must stay at
     * or below it, or the game would stop receiving touches (both finger and injected) under it.
     */
    fun maxPassthroughAlpha(context: Context): Float =
        runCatching { context.getSystemService(InputManager::class.java).maximumObscuringOpacityForTouch }
            .getOrDefault(0.8f)
            .coerceIn(0.05f, 0.8f)
}

/**
 * Gameplay reference markers: a full-screen window that draws where each mapping touches.
 *
 * Clean touch passthrough: FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE, so it never receives a touch
 * or a key, and its window alpha is capped at [OverlayParams.maxPassthroughAlpha] so Android's
 * untrusted-touch protection never drops touches meant for the game. "Hidden" sets the content to
 * View.GONE, which also hides the window surface, so nothing is left on top of the game.
 */
class MarkerLayer(
    private val context: Context,
    private val wm: WindowManager,
    displaySize: () -> Pair<Int, Int>,
) {
    private val canvas = LayoutCanvasView(context, displaySize).apply { interactive = false }
    private val lp = OverlayParams.fullScreen(touchable = false).apply { title = "PadMapper markers" }
    private var attached = false
    private val cap = OverlayParams.maxPassthroughAlpha(context)

    fun setLayout(cfg: MappingConfig?) {
        if (cfg == null) {
            canvas.icons = emptyList()
            return
        }
        canvas.setReferenceSize(cfg.referenceWidth, cfg.referenceHeight)
        canvas.icons = LayoutEditor(cfg).icons()
    }

    /** [suppressed] hides the markers regardless of [vis] (used while the editor is open). */
    fun apply(vis: IconVisibility, opacity: Float, suppressed: Boolean) {
        val hidden = suppressed || vis == IconVisibility.HIDDEN
        if (!attached) {
            if (hidden) return
            runCatching { wm.addView(canvas, lp) }
                .onSuccess { attached = true }
                .onFailure { DiagLog.e("Cannot show marker overlay", it); return }
        }
        canvas.visibility = if (hidden) View.GONE else View.VISIBLE
        val want = when (vis) {
            IconVisibility.GHOST -> OverlayParams.GHOST_ALPHA
            else -> opacity
        }.coerceIn(0.05f, cap)
        if (lp.alpha != want) {
            lp.alpha = want
            runCatching { wm.updateViewLayout(canvas, lp) }
        }
    }

    fun relayout() {
        canvas.requestLayout()
        canvas.invalidate()
    }

    fun remove() {
        if (attached) runCatching { wm.removeViewImmediate(canvas) }
        attached = false
    }

    val passthroughCap: Float get() = cap
}
