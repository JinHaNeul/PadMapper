package dev.padmapper.overlay

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams as LP
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import dev.padmapper.display.ScreenSize
import dev.padmapper.input.Button
import dev.padmapper.input.ControllerState
import dev.padmapper.mapping.ProfileStore
import dev.padmapper.util.DiagLog
import kotlin.math.roundToInt

/**
 * The full-screen, semi-transparent drag-and-drop layout editor (TYPE_APPLICATION_OVERLAY).
 *
 *  - "+ Button / + Stick / + Skill" drop a new icon in the middle of the screen and immediately put
 *    it into "Awaiting input…": the next controller input (button, trigger, D-pad, or stick) binds it.
 *  - Drag icons to their exact spot. Positions are stored in the profile's reference coordinates
 *    (2340x1080 for the bundled layouts), rounded and clamped to the screen minus any *visible*
 *    system bars (in a full-screen game the bars are hidden, so the whole panel is usable).
 *  - Tap an icon for its options: Rebind (press-to-bind), Pick… (choose from a list, no controller
 *    needed), Hold/Tap, reach −/+, cancel point (skills), Delete.
 *  - While the editor is open the mapper does not inject anything, so pressing buttons to bind
 *    them never taps the game.
 *  - The editor asks for landscape (the window's screenOrientation), like the game.
 */
class EditorOverlay(
    private val ctx: Context,
    private val wm: WindowManager,
    private val store: ProfileStore,
    private val displaySize: () -> Pair<Int, Int>,
    private val host: Host,
    val fileName0: String,
) {
    interface Host {
        /** Make sure some ControllerSource is feeding the shared state. Returns false if none can run. */
        fun ensureControllerInput(): Boolean
        fun readController(into: ControllerState)
        fun onEditorClosed(savedFileName: String?)
        fun onEditorAttached()
        fun toast(msg: String)
    }

    var fileName: String = fileName0
        private set

    private val d = ctx.resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).roundToInt()
    private val main = Handler(Looper.getMainLooper())

    /** Live landscape display size: the editor's pixel space, re-read on every geometry change. */
    private fun screen(): ScreenSize = displaySize().let { (w, h) -> ScreenSize.landscape(w, h) }

    // The stored template is normalized (0.0-1.0); edit it in this screen's pixels.
    private val editor = LayoutEditor(store.load(fileName0, screen()))
    private val detector = BindDetector()
    private val snapshot = ControllerState()

    private val root = FrameLayout(ctx).apply { setBackgroundColor(0x33000000) }
    private val canvas = LayoutCanvasView(ctx, displaySize).apply { interactive = true }
    private val toolbar = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(0xD0202830.toInt()) }
        setPadding(dp(6), dp(4), dp(6), dp(4))
    }
    private val status = TextView(ctx).apply {
        setTextColor(0xFFFFFFFF.toInt()); textSize = 12f; gravity = Gravity.CENTER
        setPadding(dp(6), dp(2), dp(6), dp(2))
    }
    private val detail = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(0xE0202830.toInt()) }
        setPadding(dp(8), dp(6), dp(8), dp(6))
        visibility = View.GONE
    }
    private var toolbarAtTop = true

    private val lp = OverlayParams.fullScreen(touchable = true).apply {
        title = "PadMapper layout editor"
        screenOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }
    private var attached = false

    // Awaiting-input state
    private var awaitingRef: IconRef? = null
    private var awaitingIsNew = false
    private var awaitingUntil = 0L
    private var discardArmedUntil = 0L
    private var noInputHint = false

    init {
        canvas.setReferenceSize(editor.config.referenceWidth, editor.config.referenceHeight)
        canvas.listener = object : LayoutCanvasView.Listener {
            override fun onIconTap(ref: IconRef) = select(ref)
            override fun onIconMove(ref: IconRef, refX: Float, refY: Float) {
                editor.move(ref, refX, refY)
                refreshIcons()
                if (canvas.selected == ref) showDetail(ref)
            }
            override fun onIconDragEnd(ref: IconRef) = select(ref)
            override fun onEmptyTap(refX: Float, refY: Float) {
                if (awaitingRef == null) select(null)
            }
        }
        root.addView(canvas, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        buildToolbar()
        root.addView(toolbar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        root.addView(detail, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        root.setOnApplyWindowInsetsListener { v, insets ->
            v.post { updateBounds() }
            insets
        }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateBounds() }
        refreshIcons()
    }

    // ------------------------------------------------------------------ window

    fun show() {
        if (attached) return
        runCatching { wm.addView(root, lp) }
            .onSuccess { attached = true; host.onEditorAttached() }
            .onFailure { DiagLog.e("Cannot open the layout editor overlay", it); host.toast("Cannot open the editor: ${it.message}") }
    }

    private fun dismiss(saved: String?) {
        stopAwaiting(keepNew = true)
        main.removeCallbacksAndMessages(null)
        if (attached) runCatching { wm.removeViewImmediate(root) }
        attached = false
        host.onEditorClosed(saved)
    }

    fun relayout() {
        // Resolution switch while editing (e.g. FHD+ -> WQHD+): keep icons at the same relative
        // place and keep unsaved edits. A plain rotation keeps the same landscape size.
        if (editor.resize(screen())) {
            canvas.setReferenceSize(editor.config.referenceWidth, editor.config.referenceHeight)
            DiagLog.i("Editor: screen is now ${editor.screen}; layout rescaled")
        }
        canvas.requestLayout()
        root.post { updateBounds(); refreshIcons() }
    }

    /**
     * Show / Ghost / Hide while editing. Hidden = "peek": the whole editor disappears *and* stops
     * taking touches, so you can look at (and even touch) the game HUD under it, then Show again
     * from the pill to continue.
     */
    fun applyVisibility(vis: IconVisibility) {
        canvas.alpha = if (vis == IconVisibility.GHOST) 0.3f else 1f
        val hidden = vis == IconVisibility.HIDDEN
        root.visibility = if (hidden) View.GONE else View.VISIBLE
        val flags = if (hidden) lp.flags or LP.FLAG_NOT_TOUCHABLE else lp.flags and LP.FLAG_NOT_TOUCHABLE.inv()
        if (flags != lp.flags) {
            lp.flags = flags
            if (attached) runCatching { wm.updateViewLayout(root, lp) }
        }
    }

    /** Keep icon centres inside the reference size minus visible system bars. */
    private fun updateBounds() {
        val c = editor.config
        val ins = root.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars())
        val w = root.width.toFloat()
        val h = root.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val l = if (ins != null) canvas.toRefX(ins.left.toFloat()) else 0f
        val t = if (ins != null) canvas.toRefY(ins.top.toFloat()) else 0f
        val r = if (ins != null) canvas.toRefX(w - ins.right) else c.referenceWidth.toFloat()
        val b = if (ins != null) canvas.toRefY(h - ins.bottom) else c.referenceHeight.toFloat()
        editor.bounds = Bounds(
            l.coerceIn(0f, c.referenceWidth.toFloat()),
            t.coerceIn(0f, c.referenceHeight.toFloat()),
            r.coerceIn(0f, c.referenceWidth.toFloat()),
            b.coerceIn(0f, c.referenceHeight.toFloat()),
        )
        updateStatus()
    }

    // ------------------------------------------------------------------ toolbar

    private fun buildToolbar() {
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(ctx.chip("+ Button") { addIcon(IconKind.BUTTON) })
        row.addView(ctx.chip("+ Stick") { addStick() })
        row.addView(ctx.chip("+ Skill") { addIcon(IconKind.SKILL) })
        row.addView(ctx.chip("Save", accent = true) { save() })
        row.addView(ctx.chip("Save as…") { showSaveAs() })
        row.addView(ctx.chip("Discard") { discard() })
        row.addView(ctx.chip("Done", accent = true) { requestDone() })
        row.addView(ctx.chip("⇅") { moveToolbar() })
        toolbar.addView(HorizontalScrollView(ctx).apply { addView(row); isHorizontalScrollBarEnabled = false })
        toolbar.addView(status)
    }

    private fun moveToolbar() {
        toolbarAtTop = !toolbarAtTop
        toolbar.layoutParams = (toolbar.layoutParams as FrameLayout.LayoutParams).apply {
            gravity = (if (toolbarAtTop) Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL
        }
        detail.layoutParams = (detail.layoutParams as FrameLayout.LayoutParams).apply {
            gravity = (if (toolbarAtTop) Gravity.BOTTOM else Gravity.TOP) or Gravity.CENTER_HORIZONTAL
        }
    }

    private fun updateStatus(extra: String? = null) {
        val c = editor.config
        val (dw, dh) = displaySize()
        val base = if (dw < dh) "Rotate to landscape (open the game first) to place icons"
        else "${c.name}${if (editor.dirty) " • unsaved" else ""} · ${c.referenceWidth}x${c.referenceHeight} (saved as 0-1) · tap an icon for options, drag to move"
        status.text = if (extra != null) "$extra\n$base" else base
    }

    private fun refreshIcons() {
        canvas.icons = editor.icons()
        updateStatus()
    }

    private fun centre(): Pair<Float, Float> {
        val b = editor.bounds
        return (b.left + b.right) / 2f to (b.top + b.bottom) / 2f
    }

    private fun addIcon(kind: IconKind) {
        if (!editor.canAdd(kind)) { updateStatus("No free touch slots left"); return }
        val (x, y) = centre()
        val ref = editor.add(kind, x, y) ?: return
        refreshIcons()
        select(ref)
        startAwaiting(ref, isNew = true)
    }

    private fun addStick() {
        val kind = when {
            editor.canAdd(IconKind.MOVE_STICK) -> IconKind.MOVE_STICK
            editor.canAdd(IconKind.AIM_STICK) -> IconKind.AIM_STICK
            else -> { updateStatus("This layout already has a move stick and an aim stick"); return }
        }
        addIcon(kind)
    }

    // ------------------------------------------------------------------ selection / detail panel

    private fun select(ref: IconRef?) {
        if (awaitingRef != null && ref != awaitingRef) stopAwaiting(keepNew = false)
        canvas.selected = ref
        if (ref == null) detail.visibility = View.GONE else showDetail(ref)
    }

    private fun showDetail(ref: IconRef) {
        val icon = editor.icon(ref) ?: run { select(null); return }
        detail.removeAllViews()
        detail.visibility = View.VISIBLE
        val c = editor.config
        val what = when (ref.kind) {
            IconKind.BUTTON -> "Button ${icon.title} · ${c.buttons[ref.index].mode.name.lowercase()}"
            IconKind.MOVE_STICK -> "Move stick (left stick) · reach ${icon.radius.roundToInt()} px"
            IconKind.AIM_STICK -> "Aim / camera (right stick${if (c.gyro.enabled) " + gyro" else ""}) · drag reach ${icon.radius.roundToInt()} px"
            IconKind.SKILL -> "Skill ${icon.title} (aim with right stick) · reach ${icon.radius.roundToInt()} px"
            IconKind.SKILL_CANCEL -> "Cancel point for skill ${c.smartCast[ref.index].button.let(Glyphs::of)} · button ${icon.title}"
        }
        detail.addView(text("$what  @ (${icon.x.roundToInt()}, ${icon.y.roundToInt()})"))

        if (awaitingRef == ref) {
            val hint = when (ref.kind) {
                IconKind.MOVE_STICK, IconKind.AIM_STICK -> "Awaiting input… move the LEFT stick (move) or RIGHT stick (aim)"
                else -> "Awaiting input… press a button, trigger or D-pad"
            }
            detail.addView(text(if (noInputHint) "$hint\nNo controller input yet: turn on the accessibility service or plug the DS4 in by USB, or use Pick…" else hint))
            val row = rowOf(
                ctx.chip("Pick…") { showPicker(ref) },
                ctx.chip("Cancel") { stopAwaiting(keepNew = false); select(if (editor.icon(ref) != null) ref else null) },
            )
            detail.addView(row)
            return
        }

        val chips = ArrayList<View>()
        chips += ctx.chip("Rebind", accent = true) { startAwaiting(ref, isNew = false) }
        if (ref.kind != IconKind.MOVE_STICK && ref.kind != IconKind.AIM_STICK) chips += ctx.chip("Pick…") { showPicker(ref) }
        if (ref.kind == IconKind.BUTTON) chips += ctx.chip("Hold/Tap") { editor.toggleMode(ref); refreshIcons(); showDetail(ref) }
        if (icon.radius > 0f) {
            chips += ctx.chip("Reach −") { editor.scaleRadius(ref, 0.9f); refreshIcons(); showDetail(ref) }
            chips += ctx.chip("Reach +") { editor.scaleRadius(ref, 1.1f); refreshIcons(); showDetail(ref) }
        }
        if (ref.kind == IconKind.SKILL) {
            chips += ctx.chip(if (c.smartCast[ref.index].cancelX == null) "Add cancel point" else "Cancel point") {
                val cref = editor.ensureCancel(ref.index)
                refreshIcons()
                select(cref)
            }
        }
        chips += ctx.chip("Delete") {
            editor.remove(ref)
            select(null)
            refreshIcons()
        }
        chips += ctx.chip("Close") { select(null) }
        detail.addView(rowOf(*chips.toTypedArray()))
    }

    private fun showPicker(ref: IconRef) {
        detail.removeAllViews()
        detail.addView(text("Pick the controller input for this icon"))
        val grid = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        Button.entries.chunked(9).forEach { chunk ->
            grid.addView(rowOf(*chunk.map { b ->
                ctx.chip(Glyphs.of(b)) { applyBind(ref, BindInput.Btn(b)) }
            }.toTypedArray()))
        }
        detail.addView(grid)
        detail.addView(rowOf(ctx.chip("Back") {
            if (awaitingRef == ref) showDetail(ref) else select(ref)
        }))
    }

    private fun text(s: String) = TextView(ctx).apply {
        text = s; textSize = 12f; setTextColor(0xFFFFFFFF.toInt()); gravity = Gravity.CENTER
    }

    private fun rowOf(vararg v: View) = HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false
        addView(LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; v.forEach { addView(it) } })
    }

    // ------------------------------------------------------------------ press-to-bind

    private fun startAwaiting(ref: IconRef, isNew: Boolean) {
        val inputOk = host.ensureControllerInput()
        host.readController(snapshot)
        noInputHint = !inputOk || !snapshot.connected
        detector.begin(snapshot)
        awaitingRef = ref
        awaitingIsNew = isNew
        awaitingUntil = SystemClock.uptimeMillis() + 15_000
        canvas.awaiting = ref
        showDetail(ref)
        main.removeCallbacks(pollTask)
        main.post(pollTask)
    }

    private val pollTask = object : Runnable {
        override fun run() {
            val ref = awaitingRef ?: return
            host.readController(snapshot)
            if (noInputHint && snapshot.connected) { noInputHint = false; showDetail(ref) }
            val got = detector.poll(snapshot)
            if (got != null) { applyBind(ref, got); return }
            if (SystemClock.uptimeMillis() > awaitingUntil) {
                stopAwaiting(keepNew = false)
                updateStatus("No input received - tap the icon and Rebind, or use Pick…")
                return
            }
            main.postDelayed(this, 16)
        }
    }

    private fun applyBind(ref: IconRef, input: BindInput) {
        val r = editor.bind(ref, input)
        if (r.isError) {
            updateStatus(r.message.removePrefix("!"))
            if (awaitingRef == ref) {
                // Wrong kind of input: keep waiting for a suitable one.
                host.readController(snapshot)
                detector.begin(snapshot)
                main.removeCallbacks(pollTask)
                main.postDelayed(pollTask, 16)
            }
            return
        }
        awaitingRef = null
        awaitingIsNew = false
        detector.cancel()
        canvas.awaiting = null
        main.removeCallbacks(pollTask)
        refreshIcons()
        updateStatus(r.message)
        select(r.ref)
    }

    /** Stop waiting. A brand-new icon that never got an input is removed unless [keepNew]. */
    private fun stopAwaiting(keepNew: Boolean) {
        val ref = awaitingRef ?: return
        awaitingRef = null
        detector.cancel()
        canvas.awaiting = null
        main.removeCallbacks(pollTask)
        if (awaitingIsNew && !keepNew) {
            editor.remove(ref)
            canvas.selected = null
            detail.visibility = View.GONE
        }
        awaitingIsNew = false
        refreshIcons()
    }

    // ------------------------------------------------------------------ save / discard / done

    private fun save(): Boolean {
        stopAwaiting(keepNew = true)
        val res = store.save(fileName, editor.config)
        return res.fold(
            onSuccess = {
                editor.markSaved()
                val warnings = editor.config.validate().filter { it.startsWith("warning") }
                updateStatus(if (warnings.isEmpty()) "Saved" else "Saved with ${warnings.size} warning(s): ${warnings.first().removePrefix("warning: ")}")
                true
            },
            onFailure = {
                updateStatus("Not saved: ${it.message}")
                false
            },
        )
    }

    fun requestDone() {
        if (!editor.dirty) { dismiss(null); return }
        if (save()) dismiss(fileName)
    }

    private fun discard() {
        val now = SystemClock.uptimeMillis()
        if (editor.dirty && now > discardArmedUntil) {
            discardArmedUntil = now + 3000
            updateStatus("Unsaved changes - tap Discard again to drop them")
            return
        }
        dismiss(null)
    }

    private fun showSaveAs() {
        stopAwaiting(keepNew = true)
        select(null)
        detail.removeAllViews()
        detail.visibility = View.VISIBLE
        detail.addView(text("Save this layout as a new template"))
        val input = EditText(ctx).apply {
            setText("${editor.config.name} copy".take(ProfileStore.MAX_NAME_LENGTH))
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setTextColor(0xFFFFFFFF.toInt())
            minWidth = dp(260)
        }
        detail.addView(input)
        fun finish(save: Boolean) {
            setFocusable(false, input)
            if (!save) { detail.visibility = View.GONE; return }
            val name = input.text.toString()
            store.create(name, editor.config)
                .onSuccess { f ->
                    fileName = f
                    editor.replace(store.load(f, screen()))
                    store.active = f
                    detail.visibility = View.GONE
                    refreshIcons()
                    updateStatus("Saved as '${editor.config.name}' and switched to it")
                }
                .onFailure { updateStatus("Not saved: ${it.message}"); setFocusable(true, input) }
        }
        input.setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_DONE) { finish(true); true } else false }
        detail.addView(rowOf(ctx.chip("Save", accent = true) { finish(true) }, ctx.chip("Cancel") { finish(false) }))
        setFocusable(true, input)
    }

    /** The editor is normally not focusable; it becomes focusable only while a name is typed. */
    private fun setFocusable(on: Boolean, field: EditText) {
        lp.flags = if (on) lp.flags and LP.FLAG_NOT_FOCUSABLE.inv() else lp.flags or LP.FLAG_NOT_FOCUSABLE
        lp.softInputMode = LP.SOFT_INPUT_ADJUST_PAN
        if (attached) runCatching { wm.updateViewLayout(root, lp) }
        val imm = ctx.getSystemService(InputMethodManager::class.java)
        if (on) {
            field.requestFocus()
            field.post { imm.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT) }
        } else {
            imm.hideSoftInputFromWindow(field.windowToken, 0)
            field.clearFocus()
        }
    }
}
