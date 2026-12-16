package dev.padmapper.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.WindowManager.LayoutParams as LP
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import dev.padmapper.mapping.ProfileStore
import kotlin.math.abs
import kotlin.math.roundToInt

/** Small rounded button used in the overlay windows (no theme or library needed). */
internal fun Context.chip(text: String, accent: Boolean = false, onClick: (View) -> Unit): TextView =
    TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(0xFFFFFFFF.toInt())
        val d = resources.displayMetrics.density
        setPadding((12 * d).toInt(), (8 * d).toInt(), (12 * d).toInt(), (8 * d).toInt())
        background = GradientDrawable().apply {
            cornerRadius = 18 * d
            setColor(if (accent) 0xFF1E88E5.toInt() else 0xFF37474F.toInt())
        }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins((3 * d).toInt(), (3 * d).toInt(), (3 * d).toInt(), (3 * d).toInt()) }
        isClickable = true
        setOnClickListener(onClick)
    }

/**
 * The compact floating control pill.
 *
 *  - Drag the round "PM" knob anywhere; on release it snaps to the nearest left/right edge
 *    (position is remembered, as an edge + a fraction of the height, so it survives rotation).
 *  - Tap the knob to expand/collapse: Edit layout, Show/Ghost/Hide icons, opacity, profile switcher, close.
 *  - It is touchable (you tap it) but never focusable, so it never takes keys or the IME from the game.
 */
@SuppressLint("ClickableViewAccessibility")
class FloatingPill(
    private val ctx: Context,
    private val wm: WindowManager,
    private val prefs: SharedPreferences,
    private val displaySize: () -> Pair<Int, Int>,
    private val actions: Actions,
) {
    interface Actions {
        fun onEditToggle()
        fun onVisibilityCycle()
        fun onOpacityChanged(opacity: Float)
        fun onProfilePicked(fileName: String)
        fun onCloseOverlay()
        fun profiles(): List<ProfileStore.ProfileInfo>
        fun activeProfile(): String
    }

    data class State(
        val editing: Boolean,
        val visibility: IconVisibility,
        val opacity: Float,
        val maxOpacity: Float,
        val profileName: String,
    )

    private val d = ctx.resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).roundToInt()

    private val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply { cornerRadius = dp(26).toFloat(); setColor(0xE0202830.toInt()) }
        setPadding(dp(4), dp(4), dp(4), dp(4))
    }
    private val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val knob = TextView(ctx).apply {
        text = "PM"
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(0xFFFFFFFF.toInt())
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFF1E88E5.toInt()) }
        layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        contentDescription = "PadMapper controls (drag to move, tap to expand)"
    }
    private val tools = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val editChip = ctx.chip("✎ Edit layout") { actions.onEditToggle() }
    private val eyeChip = ctx.chip("👁 Shown") { actions.onVisibilityCycle() }
    private val opacityChip = ctx.chip("◐") { togglePanel(Panel.OPACITY) }
    private val profileChip = ctx.chip("▤ Profile ▾") { togglePanel(Panel.PROFILES) }
    private val closeChip = ctx.chip("✕") { actions.onCloseOverlay() }
    private val panel = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }

    private enum class Panel { NONE, OPACITY, PROFILES }
    private var openPanel = Panel.NONE
    private var expanded = prefs.getBoolean(KEY_EXPANDED, true)
    private var state = State(false, IconVisibility.SHOWN, 0.6f, 0.8f, "")

    private val lp = LP(
        LP.WRAP_CONTENT, LP.WRAP_CONTENT,
        LP.TYPE_APPLICATION_OVERLAY,
        LP.FLAG_NOT_FOCUSABLE or LP.FLAG_LAYOUT_IN_SCREEN or LP.FLAG_WATCH_OUTSIDE_TOUCH,
        PixelFormat.TRANSLUCENT,
    ).apply {
        title = "PadMapper pill"
        layoutInDisplayCutoutMode = LP.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }
    private var attached = false

    companion object {
        private const val KEY_EDGE_RIGHT = "pill_edge_right"
        private const val KEY_Y = "pill_y_frac"
        private const val KEY_EXPANDED = "pill_expanded"
    }

    init {
        listOf(editChip, eyeChip, opacityChip, profileChip, closeChip).forEach { tools.addView(it) }
        row.addView(knob)
        row.addView(tools)
        root.addView(row)
        root.addView(panel)
        root.setOnTouchListener { _, e ->
            // A touch outside the pill (it still goes to the game) closes an open sub-panel.
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE && openPanel != Panel.NONE) togglePanel(Panel.NONE)
            false
        }
        knob.setOnTouchListener(DragHandler())
    }

    fun show() {
        if (attached) return
        applyEdge()
        render(state)
        runCatching { wm.addView(root, lp) }.onSuccess { attached = true }
    }

    /** Remove and re-add, so the pill sits above a window that was added after it (the editor). */
    fun bringToFront() {
        if (!attached) return
        runCatching { wm.removeViewImmediate(root) }
        attached = false
        show()
    }

    fun remove() {
        if (attached) runCatching { wm.removeViewImmediate(root) }
        attached = false
    }

    fun render(s: State) {
        state = s
        editChip.text = if (s.editing) "✓ Done editing" else "✎ Edit layout"
        eyeChip.text = when (s.visibility) {
            IconVisibility.SHOWN -> "👁 Shown"
            IconVisibility.GHOST -> "👁 Ghost"
            IconVisibility.HIDDEN -> "🚫 Hidden"
        }
        profileChip.text = "▤ ${s.profileName.take(18)} ▾"
        profileChip.alpha = if (s.editing) 0.4f else 1f
        tools.visibility = if (expanded) View.VISIBLE else View.GONE
        root.alpha = if (expanded) 1f else 0.75f
        if (openPanel == Panel.OPACITY) buildOpacityPanel()
    }

    /** Re-apply the remembered edge/height, e.g. after rotation. */
    fun reposition() {
        applyEdge()
        if (attached) runCatching { wm.updateViewLayout(root, lp) }
    }

    private fun applyEdge() {
        val (_, h) = displaySize()
        val right = prefs.getBoolean(KEY_EDGE_RIGHT, false)
        lp.gravity = Gravity.TOP or (if (right) Gravity.RIGHT else Gravity.LEFT)
        lp.x = 0
        lp.y = (prefs.getFloat(KEY_Y, 0.3f) * h).roundToInt().coerceIn(0, maxOf(0, h - dp(52)))
        // Knob on the outer edge, tools growing inward.
        row.layoutDirection = if (right) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
    }

    private fun togglePanel(p: Panel) {
        if (p == Panel.PROFILES && state.editing) return // save or discard the edit first
        openPanel = if (openPanel == p) Panel.NONE else p
        panel.removeAllViews()
        when (openPanel) {
            Panel.NONE -> Unit
            Panel.OPACITY -> buildOpacityPanel()
            Panel.PROFILES -> buildProfilePanel()
        }
        panel.visibility = if (openPanel == Panel.NONE) View.GONE else View.VISIBLE
    }

    private fun buildOpacityPanel() {
        panel.removeAllViews()
        val maxPct = (state.maxOpacity * 100).roundToInt()
        val label = TextView(ctx).apply {
            setTextColor(0xFFFFFFFF.toInt()); textSize = 12f
            setPadding(dp(8), dp(4), dp(8), 0)
            text = "Icon opacity ${(state.opacity * 100).roundToInt()}% (max $maxPct% so touches still reach the game)"
        }
        val bar = SeekBar(ctx).apply {
            max = maxPct - 5
            progress = ((state.opacity * 100).roundToInt() - 5).coerceIn(0, max)
            layoutParams = LinearLayout.LayoutParams(dp(260), ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val v = (p + 5) / 100f
                    label.text = "Icon opacity ${p + 5}% (max $maxPct% so touches still reach the game)"
                    actions.onOpacityChanged(v)
                }
                override fun onStartTrackingTouch(sb: SeekBar) = Unit
                override fun onStopTrackingTouch(sb: SeekBar) = Unit
            })
        }
        panel.addView(label)
        panel.addView(bar)
    }

    private fun buildProfilePanel() {
        val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val active = actions.activeProfile()
        for (p in actions.profiles()) {
            val mark = if (p.fileName == active) "● " else "○ "
            list.addView(ctx.chip(mark + p.displayName + if (p.error != null) " (broken)" else "", accent = p.fileName == active) {
                togglePanel(Panel.NONE)
                if (p.error == null) actions.onProfilePicked(p.fileName)
            })
        }
        val scroll = ScrollView(ctx).apply {
            addView(list)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        panel.addView(scroll)
        // Keep long lists from running off a 1080 px tall landscape screen.
        scroll.post {
            val maxH = (displaySize().second * 0.6f).roundToInt()
            if (scroll.height > maxH) scroll.layoutParams = scroll.layoutParams.apply { height = maxH }
        }
    }

    private inner class DragHandler : View.OnTouchListener {
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0
        private var startY = 0
        private var dragging = false
        private val loc = IntArray(2)

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX; downRawY = e.rawY
                    root.getLocationOnScreen(loc)
                    startX = loc[0]; startY = loc[1]
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downRawX
                    val dy = e.rawY - downRawY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                        dragging = true
                        lp.gravity = Gravity.TOP or Gravity.LEFT
                    }
                    if (dragging) {
                        lp.x = (startX + dx).roundToInt()
                        lp.y = (startY + dy).roundToInt()
                        if (attached) runCatching { wm.updateViewLayout(root, lp) }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) snap() else if (e.actionMasked == MotionEvent.ACTION_UP) {
                        expanded = !expanded
                        prefs.edit().putBoolean(KEY_EXPANDED, expanded).apply()
                        if (!expanded) togglePanel(Panel.NONE)
                        render(state)
                    }
                    dragging = false
                }
            }
            return true
        }

        private fun snap() {
            val (w, h) = displaySize()
            val centre = lp.x + root.width / 2f
            val right = centre > w / 2f
            val y = lp.y.coerceIn(0, maxOf(0, h - root.height))
            prefs.edit()
                .putBoolean(KEY_EDGE_RIGHT, right)
                .putFloat(KEY_Y, if (h > 0) y.toFloat() / h else 0.3f)
                .apply()
            reposition()
        }
    }
}
