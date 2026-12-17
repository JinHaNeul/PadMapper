package dev.padmapper.overlay

import dev.padmapper.display.ScreenSize
import dev.padmapper.input.Button
import dev.padmapper.inject.PointerState
import dev.padmapper.mapping.ButtonMapping
import dev.padmapper.mapping.CameraZone
import dev.padmapper.mapping.CoordinateMapper
import dev.padmapper.mapping.MappingConfig
import dev.padmapper.mapping.SmartCastMapping
import dev.padmapper.mapping.StickZone
import dev.padmapper.mapping.TapMode
import kotlin.math.roundToInt

/** What a placed icon is. */
enum class IconKind {
    /** Tap / hold a point ([ButtonMapping]). */
    BUTTON,
    /** Movement joystick, driven by the left stick ([StickZone]). */
    MOVE_STICK,
    /** Camera / aim anchor, driven by the right stick and gyro ([CameraZone]). */
    AIM_STICK,
    /** MOBA skill: hold to touch, aim with the right stick, release to cast ([SmartCastMapping]). */
    SKILL,
    /** The point a skill is dragged to when its cancel button is pressed. */
    SKILL_CANCEL,
}

/** Identifies one icon in the current config. [index] is the list index for BUTTON/SKILL/SKILL_CANCEL. */
data class IconRef(val kind: IconKind, val index: Int = 0)

/** One drawable icon, in the profile's reference coordinates. */
data class Icon(
    val ref: IconRef,
    val x: Float,
    val y: Float,
    /** Stick / skill reach (px, reference), 0 for plain buttons. */
    val radius: Float,
    /** Big text: the bound input, e.g. "R2", "✕", "L-stick". */
    val title: String,
    /** Small text: the user's label or the mode. */
    val subtitle: String,
)

/** A rectangle in reference coordinates that icon centres must stay inside. */
data class Bounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun clampX(x: Float) = x.coerceIn(left, maxOf(left, right))
    fun clampY(y: Float) = y.coerceIn(top, maxOf(top, bottom))
}

/**
 * Editable layout. All edits are immutable copies of [MappingConfig], so the result is always a
 * valid, serialisable profile. The editor works in the PIXELS of the current screen
 * (config.referenceWidth x referenceHeight = the live display size); coordinates are rounded to
 * whole pixels and clamped to [bounds] (the screen minus any visible system bars). Saving
 * converts them back to normalized 0.0-1.0 ([CoordinateMapper.toNormalized]); [resize] follows a
 * resolution change without losing edits.
 *
 * Pure Kotlin (no Android APIs), so it is unit-tested.
 */
class LayoutEditor(initial: MappingConfig) {

    var config: MappingConfig = initial
        private set

    var dirty = false
        private set

    var bounds = Bounds(0f, 0f, initial.referenceWidth.toFloat(), initial.referenceHeight.toFloat())

    fun markSaved() { dirty = false }

    /** The screen this layout's pixels are for. */
    val screen: ScreenSize get() = ScreenSize.landscape(config.referenceWidth, config.referenceHeight)

    /**
     * Move the layout to a new screen size (resolution switch, e.g. FHD+ -> WQHD+), keeping every
     * icon at the same normalized position. Does not change [dirty]. Returns true if it changed.
     */
    fun resize(to: ScreenSize): Boolean {
        if (!to.isValid || to == screen) return false
        val old = screen
        config = CoordinateMapper.rescale(config, to)
        val sx = to.width.toFloat() / old.width
        val sy = to.height.toFloat() / old.height
        bounds = Bounds(bounds.left * sx, bounds.top * sy, bounds.right * sx, bounds.bottom * sy)
        return true
    }

    fun replace(cfg: MappingConfig) {
        config = cfg
        dirty = false
    }

    private fun set(cfg: MappingConfig) {
        if (cfg != config) {
            config = cfg
            dirty = true
        }
    }

    // ------------------------------------------------------------------ read

    fun icons(): List<Icon> {
        val c = config
        val out = ArrayList<Icon>()
        c.leftStick?.let { out += Icon(IconRef(IconKind.MOVE_STICK), it.x, it.y, it.radius, "L-stick", "Move") }
        c.camera?.let {
            out += Icon(IconRef(IconKind.AIM_STICK), it.x, it.y, it.ratchetRadius, "R-stick", if (c.gyro.enabled) "Aim + gyro" else "Aim")
        }
        c.buttons.forEachIndexed { i, b ->
            out += Icon(IconRef(IconKind.BUTTON, i), b.x, b.y, 0f, Glyphs.of(b.button), b.label.ifBlank { b.mode.name.lowercase() })
        }
        c.smartCast.forEachIndexed { i, s ->
            out += Icon(IconRef(IconKind.SKILL, i), s.x, s.y, s.radius, Glyphs.of(s.button), s.label.ifBlank { "Skill" })
            if (s.cancelX != null && s.cancelY != null) {
                out += Icon(IconRef(IconKind.SKILL_CANCEL, i), s.cancelX, s.cancelY, 0f,
                    s.cancelButton?.let { Glyphs.of(it) } ?: "✕", "Cancel")
            }
        }
        return out
    }

    fun icon(ref: IconRef): Icon? = icons().firstOrNull { it.ref == ref }

    /** Mappings in use; the injector has a fixed number of slots. */
    val slotsUsed: Int get() = 2 + config.buttons.size + config.smartCast.size

    fun canAdd(kind: IconKind): Boolean = when (kind) {
        IconKind.MOVE_STICK -> config.leftStick == null
        IconKind.AIM_STICK -> config.camera == null
        IconKind.BUTTON, IconKind.SKILL -> slotsUsed < PointerState.MAX_SLOTS
        IconKind.SKILL_CANCEL -> false
    }

    // ------------------------------------------------------------------ edit

    private fun r(v: Float) = v.roundToInt().toFloat()
    private fun cx(x: Float) = r(bounds.clampX(x))
    private fun cy(y: Float) = r(bounds.clampY(y))

    /** Move an icon's centre (reference coordinates). Returns the clamped position. */
    fun move(ref: IconRef, x: Float, y: Float): Pair<Float, Float> {
        val nx = cx(x)
        val ny = cy(y)
        val c = config
        set(
            when (ref.kind) {
                IconKind.MOVE_STICK -> c.copy(leftStick = c.leftStick?.copy(x = nx, y = ny))
                IconKind.AIM_STICK -> c.copy(camera = c.camera?.copy(x = nx, y = ny))
                IconKind.BUTTON -> c.copy(buttons = c.buttons.update(ref.index) { it.copy(x = nx, y = ny) })
                IconKind.SKILL -> c.copy(smartCast = c.smartCast.update(ref.index) { it.copy(x = nx, y = ny) })
                IconKind.SKILL_CANCEL -> c.copy(smartCast = c.smartCast.update(ref.index) { it.copy(cancelX = nx, cancelY = ny) })
            },
        )
        return nx to ny
    }

    /**
     * Add an icon at (x, y). Buttons and skills start bound to [initial] (the editor immediately asks
     * for a real input). Returns the new ref, or null if it cannot be added.
     */
    fun add(kind: IconKind, x: Float, y: Float, initial: Button = Button.CROSS): IconRef? {
        if (!canAdd(kind)) return null
        val nx = cx(x)
        val ny = cy(y)
        val c = config
        val refH = c.referenceHeight.toFloat()
        return when (kind) {
            IconKind.MOVE_STICK -> {
                set(c.copy(leftStick = StickZone(nx, ny, radius = r(refH * 0.15f))))
                IconRef(IconKind.MOVE_STICK)
            }
            IconKind.AIM_STICK -> {
                set(c.copy(camera = CameraZone(nx, ny, ratchetRadius = r(refH * 0.28f))))
                IconRef(IconKind.AIM_STICK)
            }
            IconKind.BUTTON -> {
                set(c.copy(buttons = c.buttons + ButtonMapping(initial, nx, ny)))
                IconRef(IconKind.BUTTON, c.buttons.size)
            }
            IconKind.SKILL -> {
                set(c.copy(smartCast = c.smartCast + SmartCastMapping(initial, nx, ny, radius = r(refH * 0.21f))))
                IconRef(IconKind.SKILL, c.smartCast.size)
            }
            IconKind.SKILL_CANCEL -> null
        }
    }

    fun remove(ref: IconRef) {
        val c = config
        set(
            when (ref.kind) {
                IconKind.MOVE_STICK -> c.copy(leftStick = null)
                IconKind.AIM_STICK -> c.copy(camera = null)
                IconKind.BUTTON -> c.copy(buttons = c.buttons.filterIndexed { i, _ -> i != ref.index })
                IconKind.SKILL -> c.copy(smartCast = c.smartCast.filterIndexed { i, _ -> i != ref.index })
                IconKind.SKILL_CANCEL -> c.copy(smartCast = c.smartCast.update(ref.index) {
                    it.copy(cancelButton = null, cancelX = null, cancelY = null)
                })
            },
        )
    }

    /**
     * Bind [input] to an icon. Returns a message for the user: an error (starting with "!") if the
     * input does not fit this kind of icon, otherwise a short confirmation, possibly with a warning.
     *
     * Stick icons accept either stick: moving the *other* stick swaps the move and aim zones (or
     * turns this zone into the other kind if that one does not exist yet), because the left stick
     * always drives the move zone and the right stick always drives the aim zone.
     */
    fun bind(ref: IconRef, input: BindInput): BindResult {
        val c = config
        return when (ref.kind) {
            IconKind.BUTTON -> {
                val b = (input as? BindInput.Btn)?.button
                    ?: return BindResult(ref, "!This is a button icon: press a button, trigger or D-pad")
                set(c.copy(buttons = c.buttons.update(ref.index) { it.copy(button = b) }))
                BindResult(ref, "Bound to ${Glyphs.of(b)}" + duplicateWarning(b, ref))
            }
            IconKind.SKILL -> {
                val b = (input as? BindInput.Btn)?.button
                    ?: return BindResult(ref, "!Skills are held with a button and aimed with the right stick: press a button")
                set(c.copy(smartCast = c.smartCast.update(ref.index) { it.copy(button = b) }))
                BindResult(ref, "Bound to ${Glyphs.of(b)}" + duplicateWarning(b, ref))
            }
            IconKind.SKILL_CANCEL -> {
                val b = (input as? BindInput.Btn)?.button
                    ?: return BindResult(ref, "!Press the button that should cancel this skill")
                set(c.copy(smartCast = c.smartCast.update(ref.index) { it.copy(cancelButton = b) }))
                BindResult(ref, "Cancel bound to ${Glyphs.of(b)}")
            }
            IconKind.MOVE_STICK, IconKind.AIM_STICK -> {
                val wantMove = when (input) {
                    BindInput.LeftStick -> true
                    BindInput.RightStick -> false
                    is BindInput.Btn -> return BindResult(ref, "!This is a stick icon: move the left or right stick")
                }
                val isMove = ref.kind == IconKind.MOVE_STICK
                if (wantMove == isMove) return BindResult(ref, "Bound to ${input.shortName}")
                swapSticks(isMove)
                BindResult(IconRef(if (wantMove) IconKind.MOVE_STICK else IconKind.AIM_STICK), "Bound to ${input.shortName}")
            }
        }
    }

    data class BindResult(val ref: IconRef, val message: String) {
        val isError get() = message.startsWith("!")
    }

    private fun swapSticks(fromMove: Boolean) {
        val c = config
        val ls = c.leftStick
        val cam = c.camera
        set(
            if (fromMove) {
                val p = ls!!
                c.copy(
                    camera = (cam ?: CameraZone(p.x, p.y, ratchetRadius = r(c.referenceHeight * 0.28f))).copy(x = p.x, y = p.y),
                    leftStick = cam?.let { p.copy(x = it.x, y = it.y) },
                )
            } else {
                val p = cam!!
                c.copy(
                    leftStick = (ls ?: StickZone(p.x, p.y, radius = r(c.referenceHeight * 0.15f))).copy(x = p.x, y = p.y),
                    camera = ls?.let { p.copy(x = it.x, y = it.y) },
                )
            },
        )
    }

    private fun duplicateWarning(b: Button, self: IconRef): String {
        val c = config
        val others = c.buttons.indices.filter { IconRef(IconKind.BUTTON, it) != self && c.buttons[it].button == b }.size +
            c.smartCast.indices.filter { IconRef(IconKind.SKILL, it) != self && c.smartCast[it].button == b }.size
        val gyro = if (c.gyro.enabled && (c.gyro.adsButton == b || c.gyro.toggleButton == b)) " (also used by gyro)" else ""
        return when {
            others > 0 -> " - note: ${Glyphs.of(b)} is also bound to $others other icon(s)$gyro"
            gyro.isNotEmpty() -> " -$gyro"
            else -> ""
        }
    }

    fun toggleMode(ref: IconRef): TapMode? {
        if (ref.kind != IconKind.BUTTON) return null
        var mode = TapMode.HOLD
        set(config.copy(buttons = config.buttons.update(ref.index) {
            mode = if (it.mode == TapMode.HOLD) TapMode.TAP else TapMode.HOLD
            it.copy(mode = mode)
        }))
        return mode
    }

    /** Scale a stick / skill / aim radius by [factor] (kept between 30 px and half the screen height). */
    fun scaleRadius(ref: IconRef, factor: Float) {
        val c = config
        val max = c.referenceHeight / 2f
        fun s(v: Float) = r((v * factor).coerceIn(30f, max))
        set(
            when (ref.kind) {
                IconKind.MOVE_STICK -> c.copy(leftStick = c.leftStick?.let { it.copy(radius = s(it.radius)) })
                IconKind.AIM_STICK -> c.copy(camera = c.camera?.let { it.copy(ratchetRadius = s(it.ratchetRadius)) })
                IconKind.SKILL -> c.copy(smartCast = c.smartCast.update(ref.index) { it.copy(radius = s(it.radius)) })
                else -> c
            },
        )
    }

    /** Give a skill a cancel point (if it has none) near the top of the screen. Returns its ref. */
    fun ensureCancel(skillIndex: Int): IconRef {
        val c = config
        val s = c.smartCast[skillIndex]
        if (s.cancelX == null || s.cancelY == null) {
            val x = cx(s.x)
            val y = cy(c.referenceHeight * 0.2f)
            set(c.copy(smartCast = c.smartCast.update(skillIndex) {
                it.copy(cancelX = x, cancelY = y, cancelButton = it.cancelButton ?: Button.CIRCLE)
            }))
        }
        return IconRef(IconKind.SKILL_CANCEL, skillIndex)
    }

    private inline fun <T> List<T>.update(i: Int, f: (T) -> T): List<T> =
        mapIndexed { j, v -> if (j == i) f(v) else v }
}
