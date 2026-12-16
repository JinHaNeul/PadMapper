package dev.padmapper.overlay

import dev.padmapper.input.Button
import dev.padmapper.input.ControllerState
import kotlin.math.sqrt

/** A controller input that an icon can be bound to. */
sealed class BindInput {
    data class Btn(val button: Button) : BindInput()
    data object LeftStick : BindInput()
    data object RightStick : BindInput()

    val shortName: String
        get() = when (this) {
            is Btn -> Glyphs.of(button)
            LeftStick -> "L-stick"
            RightStick -> "R-stick"
        }
}

/**
 * Press-to-bind: watches controller snapshots (from whatever [dev.padmapper.input.ControllerSource]
 * is running) and reports the first input that goes from "not active" to "active".
 *
 * Anything already held when [begin] is called (a resting trigger, a stick that is pushed, the
 * button that opened the editor) is ignored until it is released, so it cannot bind by accident.
 * Buttons, triggers and D-pad win over sticks when both arrive in the same poll.
 *
 * Pure Kotlin (no Android APIs), so it is unit-tested. Source-agnostic: a Steam Controller 2 source
 * only has to fill the same [ControllerState].
 */
class BindDetector(
    private val triggerThreshold: Float = 0.5f,
    private val stickThreshold: Float = 0.6f,
) {
    private val held = HashSet<BindInput>()
    private var armed = false

    val isAwaiting: Boolean get() = armed

    fun begin(current: ControllerState) {
        held.clear()
        held += active(current)
        armed = true
    }

    fun cancel() {
        armed = false
        held.clear()
    }

    /** Feed one snapshot. Returns the newly pressed input (and disarms), or null. */
    fun poll(s: ControllerState): BindInput? {
        if (!armed) return null
        val now = active(s)
        held.retainAll(now) // released inputs may be pressed again to bind
        val fresh = now.filter { it !in held }
        if (fresh.isEmpty()) return null
        val pick = fresh.firstOrNull { it is BindInput.Btn } ?: fresh.first()
        armed = false
        held.clear()
        return pick
    }

    private fun active(s: ControllerState): List<BindInput> {
        val out = ArrayList<BindInput>(4)
        for (b in Button.entries) {
            val on = when (b) {
                Button.L2 -> s.pressed(b) || s.l2 >= triggerThreshold
                Button.R2 -> s.pressed(b) || s.r2 >= triggerThreshold
                else -> s.pressed(b)
            }
            if (on) out += BindInput.Btn(b)
        }
        if (sqrt(s.lx * s.lx + s.ly * s.ly) >= stickThreshold) out += BindInput.LeftStick
        if (sqrt(s.rx * s.rx + s.ry * s.ry) >= stickThreshold) out += BindInput.RightStick
        return out
    }
}

/** Short on-screen names for controller buttons (DualShock 4 face symbols). */
object Glyphs {
    fun of(b: Button): String = when (b) {
        Button.CROSS -> "✕"
        Button.CIRCLE -> "○"
        Button.SQUARE -> "□"
        Button.TRIANGLE -> "△"
        Button.DPAD_UP -> "D↑"
        Button.DPAD_DOWN -> "D↓"
        Button.DPAD_LEFT -> "D←"
        Button.DPAD_RIGHT -> "D→"
        Button.SHARE -> "SHR"
        Button.OPTIONS -> "OPT"
        Button.TOUCHPAD -> "TP"
        else -> b.name
    }
}
