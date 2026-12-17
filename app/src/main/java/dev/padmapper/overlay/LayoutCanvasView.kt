package dev.padmapper.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.hypot

/**
 * Draws the mapping icons of a layout on top of the game.
 *
 * Used twice:
 *  - by [MarkerLayer] as passive "reference markers" during gameplay (never touchable);
 *  - by [EditorOverlay] as the drag-and-drop surface ([interactive] = true).
 *
 * Icons come in the pixel space of the layout they were resolved for (normally the live display
 * size, from the normalized template via [dev.padmapper.mapping.CoordinateMapper]). They are
 * mapped to this view with a per-axis scale (1:1 when the sizes match), so what you see is exactly
 * where the injected finger lands.
 */
@SuppressLint("ViewConstructor")
class LayoutCanvasView(
    context: Context,
    /** Current logical display size in its current rotation (the injection space). */
    private val displaySize: () -> Pair<Int, Int>,
) : View(context) {

    interface Listener {
        fun onIconTap(ref: IconRef)
        /** Called while dragging; returns the (clamped) reference position actually used. */
        fun onIconMove(ref: IconRef, refX: Float, refY: Float)
        fun onIconDragEnd(ref: IconRef)
        fun onEmptyTap(refX: Float, refY: Float)
    }

    var listener: Listener? = null
    var interactive = false
    var icons: List<Icon> = emptyList()
        set(v) { field = v; invalidate() }
    var selected: IconRef? = null
        set(v) { field = v; invalidate() }
    var awaiting: IconRef? = null
        set(v) { field = v; invalidate() }
    private var refW = 2340f
    private var refH = 1080f

    fun setReferenceSize(w: Int, h: Int) {
        refW = w.toFloat(); refH = h.toFloat()
        recomputeTransform()
        invalidate()
    }

    // ref -> view transform
    private var sx = 1f
    private var sy = 1f
    private var ox = 0f
    private var oy = 0f
    private val loc = IntArray(2)

    /** False while the display is portrait (layouts are landscape-only). */
    var landscape = true
        private set

    private fun recomputeTransform() {
        val (dw, dh) = displaySize()
        landscape = dw >= dh
        sx = dw / refW
        sy = dh / refH
        if (isAttachedToWindow) getLocationOnScreen(loc) else { loc[0] = 0; loc[1] = 0 }
        ox = loc[0].toFloat()
        oy = loc[1].toFloat()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        recomputeTransform()
    }

    fun toViewX(rx: Float) = rx * sx - ox
    fun toViewY(ry: Float) = ry * sy - oy
    fun toRefX(vx: Float) = (vx + ox) / sx
    fun toRefY(vy: Float) = (vy + oy) / sy
    /** Reference px per view px, for converting screen insets. */
    val refPerPxX get() = 1f / sx
    val refPerPxY get() = 1f / sy

    // ------------------------------------------------------------------ drawing

    private val density = resources.displayMetrics.density
    private val badgeR = 24f * density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB0000000.toInt() }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * density }
    private val reach = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        pathEffect = DashPathEffect(floatArrayOf(10f * density, 8f * density), 0f)
    }
    private val title = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
        textSize = 14f * density
    }
    private val sub = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
        textSize = 10f * density
        setShadowLayer(3f * density, 0f, 0f, 0xFF000000.toInt())
    }
    private val highlight = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 4f * density; color = 0xFFFFEB3B.toInt()
    }

    private fun colorOf(k: IconKind): Int = when (k) {
        IconKind.BUTTON -> 0xFF4FC3F7.toInt()
        IconKind.MOVE_STICK -> 0xFF81C784.toInt()
        IconKind.AIM_STICK -> 0xFFFFB74D.toInt()
        IconKind.SKILL -> 0xFFBA68C8.toInt()
        IconKind.SKILL_CANCEL -> 0xFFE57373.toInt()
    }

    override fun onDraw(canvas: Canvas) {
        if (!landscape) return
        val byRef = icons.associateBy { it.ref }
        for (ic in icons) {
            val x = toViewX(ic.x)
            val y = toViewY(ic.y)
            val c = colorOf(ic.ref.kind)
            if (interactive && ic.radius > 0f) {
                reach.color = (c and 0x00FFFFFF) or 0x99000000.toInt()
                canvas.drawOval(x - ic.radius * sx, y - ic.radius * sy, x + ic.radius * sx, y + ic.radius * sy, reach)
            }
            if (interactive && ic.ref.kind == IconKind.SKILL_CANCEL) {
                byRef[IconRef(IconKind.SKILL, ic.ref.index)]?.let { s ->
                    reach.color = (c and 0x00FFFFFF) or 0x99000000.toInt()
                    canvas.drawLine(toViewX(s.x), toViewY(s.y), x, y, reach)
                }
            }
            val r = if (ic.ref.kind == IconKind.SKILL_CANCEL) badgeR * 0.75f else badgeR
            canvas.drawCircle(x, y, r, fill)
            ring.color = c
            canvas.drawCircle(x, y, r, ring)
            val isAwaiting = ic.ref == awaiting
            if (ic.ref == selected || isAwaiting) canvas.drawCircle(x, y, r + 5f * density, highlight)
            val t = if (isAwaiting) "…" else ic.title
            title.textSize = (if (t.length > 3) 11f else 14f) * density
            canvas.drawText(t, x, y - (title.ascent() + title.descent()) / 2f, title)
            val s = if (isAwaiting) "Awaiting input…" else ic.subtitle
            if (s.isNotEmpty()) canvas.drawText(s.take(18), x, y + r + 12f * density, sub)
        }
    }

    // ------------------------------------------------------------------ touch (edit mode only)

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var dragRef: IconRef? = null
    private var grabDx = 0f
    private var grabDy = 0f
    private var downX = 0f
    private var downY = 0f
    private var dragging = false

    private fun hit(vx: Float, vy: Float): Icon? {
        var best: Icon? = null
        var bestD = badgeR * 1.4f
        // Later icons draw on top, so prefer them on ties.
        for (ic in icons.asReversed()) {
            val d = hypot(toViewX(ic.x) - vx, toViewY(ic.y) - vy)
            if (d < bestD) { bestD = d; best = ic }
        }
        return best
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!interactive || !landscape) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y
                dragging = false
                val h = hit(e.x, e.y)
                dragRef = h?.ref
                if (h != null) {
                    grabDx = toViewX(h.x) - e.x
                    grabDy = toViewY(h.y) - e.y
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val ref = dragRef ?: return true
                if (!dragging && hypot(e.x - downX, e.y - downY) > slop) dragging = true
                if (dragging) listener?.onIconMove(ref, toRefX(e.x + grabDx), toRefY(e.y + grabDy))
                return true
            }
            MotionEvent.ACTION_UP -> {
                val ref = dragRef
                when {
                    ref != null && dragging -> listener?.onIconDragEnd(ref)
                    ref != null -> listener?.onIconTap(ref)
                    else -> listener?.onEmptyTap(toRefX(e.x), toRefY(e.y))
                }
                dragRef = null
                dragging = false
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragRef?.let { if (dragging) listener?.onIconDragEnd(it) }
                dragRef = null
                dragging = false
                return true
            }
        }
        return true
    }
}
