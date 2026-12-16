package dev.padmapper.mapping

import dev.padmapper.input.Button
import dev.padmapper.input.ControllerState
import dev.padmapper.inject.PointerState
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Converts one controller snapshot into the set of virtual fingers for this frame.
 * Pure logic (no Android APIs) so it can be unit-tested; runs on the frame thread.
 *
 * Slots: 0 = left stick, 1 = camera, 2.. = buttons[i], then smartCast[j].
 */
class ZoneMapper(cfg: MappingConfig, private val gyro: GyroProcessor) {

    companion object {
        const val SLOT_LEFT = 0
        const val SLOT_CAMERA = 1
        const val SLOT_FIRST_BUTTON = 2
    }

    private var cfg: MappingConfig = cfg
    private var width = cfg.referenceWidth.toFloat()
    private var height = cfg.referenceHeight.toFloat()

    // Edge detection
    private var prevButtons = 0

    // Left stick
    private var leftDown = false

    // Camera finger
    private var camDown = false
    private var camLiftNext = false
    private var camOffX = 0f
    private var camOffY = 0f
    private var camPendX = 0f
    private var camPendY = 0f
    private var camLastMoveMs = 0L

    // Gyro modes
    private var adsToggled = false
    private var gyroAlwaysOn = cfg.gyro.alwaysOn
    var adsActive = false
        private set
    var gyroActive = false
        private set

    // Buttons
    private var tapUntil = LongArray(cfg.buttons.size)

    // Smart cast
    private var castHeld = BooleanArray(cfg.smartCast.size)
    private var castFirstFrame = BooleanArray(cfg.smartCast.size)
    private var castCancel = BooleanArray(cfg.smartCast.size)
    private var castX = FloatArray(cfg.smartCast.size)
    private var castY = FloatArray(cfg.smartCast.size)
    private var castOrder = LongArray(cfg.smartCast.size)
    private var castCounter = 0L

    private val gyroOut = FloatArray(2)

    /** Swap profile (e.g. after a rotation/resolution change). Releases everything. */
    fun setConfig(newCfg: MappingConfig) {
        cfg = newCfg
        width = newCfg.referenceWidth.toFloat()
        height = newCfg.referenceHeight.toFloat()
        tapUntil = LongArray(newCfg.buttons.size)
        castHeld = BooleanArray(newCfg.smartCast.size)
        castFirstFrame = BooleanArray(newCfg.smartCast.size)
        castCancel = BooleanArray(newCfg.smartCast.size)
        castX = FloatArray(newCfg.smartCast.size)
        castY = FloatArray(newCfg.smartCast.size)
        castOrder = LongArray(newCfg.smartCast.size)
        gyroAlwaysOn = newCfg.gyro.alwaysOn
        reset()
    }

    /** Forget all finger state (after the injector restarted, or on stop). */
    fun reset() {
        leftDown = false
        camDown = false; camLiftNext = false
        camOffX = 0f; camOffY = 0f; camPendX = 0f; camPendY = 0f
        adsToggled = false; adsActive = false
        castHeld.fill(false); castCancel.fill(false)
        tapUntil.fill(0L)
        prevButtons = 0
        gyro.reset()
    }

    private fun isPressed(s: ControllerState, b: Button): Boolean = when (b) {
        Button.L2 -> s.pressed(b) || s.l2 >= cfg.triggerThreshold
        Button.R2 -> s.pressed(b) || s.r2 >= cfg.triggerThreshold
        else -> s.pressed(b)
    }

    private fun buttonsMask(s: ControllerState): Int {
        var m = s.buttons
        if (s.l2 >= cfg.triggerThreshold) m = m or Button.L2.mask
        if (s.r2 >= cfg.triggerThreshold) m = m or Button.R2.mask
        return m
    }

    fun frame(s: ControllerState, nowMs: Long, dtSec: Float, ps: PointerState) {
        val mask = buttonsMask(s)
        val rising = mask and prevButtons.inv()
        prevButtons = mask

        // ---- Gyro mode state ----
        val g = cfg.gyro
        g.toggleButton?.let { if ((rising and it.mask) != 0) gyroAlwaysOn = !gyroAlwaysOn }
        adsActive = when (val b = g.adsButton) {
            null -> false
            else -> when (g.adsMode) {
                AdsMode.HOLD -> isPressed(s, b)
                AdsMode.TOGGLE -> {
                    if ((rising and b.mask) != 0) adsToggled = !adsToggled
                    adsToggled
                }
            }
        }
        gyroActive = g.enabled && (gyroAlwaysOn || adsActive)

        // ---- Left stick ----
        cfg.leftStick?.let { z ->
            val (vx, vy) = radial(s.lx, s.ly, z.deadzone, 1f)
            if (vx != 0f || vy != 0f) {
                if (!leftDown) {
                    // First frame: touch down at the centre so the game anchors its joystick there.
                    leftDown = true
                    ps.touch(SLOT_LEFT, clampX(z.x), clampY(z.y))
                } else {
                    ps.touch(SLOT_LEFT, clampX(z.x + vx * z.radius), clampY(z.y + vy * z.radius))
                }
            } else {
                leftDown = false
            }
        }

        // ---- Smart cast (captures the right stick while held) ----
        var newestCast = -1
        for (j in cfg.smartCast.indices) {
            val m = cfg.smartCast[j]
            val held = isPressed(s, m.button)
            if (held && !castHeld[j]) {
                castHeld[j] = true
                castFirstFrame[j] = true
                castCancel[j] = false
                castX[j] = m.x; castY[j] = m.y
                castOrder[j] = ++castCounter
            } else if (!held && castHeld[j]) {
                castHeld[j] = false // finger lifts at its last position = cast (or cancel)
            }
            if (castHeld[j] && (newestCast < 0 || castOrder[j] > castOrder[newestCast])) newestCast = j
        }
        for (j in cfg.smartCast.indices) {
            if (!castHeld[j]) continue
            val m = cfg.smartCast[j]
            val slot = SLOT_FIRST_BUTTON + cfg.buttons.size + j
            if (m.cancelButton != null && m.cancelX != null && m.cancelY != null && isPressed(s, m.cancelButton)) {
                castCancel[j] = true
            }
            if (castFirstFrame[j]) {
                castFirstFrame[j] = false
            } else if (castCancel[j]) {
                castX[j] = m.cancelX!!; castY[j] = m.cancelY!!
            } else if (j == newestCast) {
                val (vx, vy) = radial(s.rx, s.ry, m.deadzone, 1f)
                castX[j] = m.x + vx * m.radius
                castY[j] = m.y + vy * m.radius
            }
            ps.touch(slot, clampX(castX[j]), clampY(castY[j]))
        }

        // ---- Camera finger: right stick + gyro on ONE pointer ----
        cfg.camera?.let { cam -> cameraFrame(cam, s, nowMs, dtSec, newestCast >= 0, ps) }
            ?: gyro.drain(0f, false, gyroOut)

        // ---- Buttons ----
        for (i in cfg.buttons.indices) {
            val b = cfg.buttons[i]
            val slot = SLOT_FIRST_BUTTON + i
            val down = when (b.mode) {
                TapMode.HOLD -> isPressed(s, b.button)
                TapMode.TAP -> {
                    if ((rising and b.button.mask) != 0) tapUntil[i] = nowMs + b.tapMs
                    nowMs < tapUntil[i]
                }
            }
            if (down) ps.touch(slot, clampX(b.x), clampY(b.y))
        }
    }

    private fun cameraFrame(
        cam: CameraZone, s: ControllerState, nowMs: Long, dtSec: Float, stickCaptured: Boolean, ps: PointerState,
    ) {
        var dx = 0f
        var dy = 0f
        if (!stickCaptured) {
            val ry = if (cam.invertStickY) -s.ry else s.ry
            val (vx, vy) = radial(s.rx, ry, cam.stickDeadzone, cam.stickCurve)
            dx += vx * cam.stickSpeed * dtSec
            dy += vy * cam.stickSpeed * dtSec
        }
        val sens = if (adsActive) cfg.gyro.adsSensitivity else cfg.gyro.hipSensitivity
        if (gyro.drain(sens, gyroActive, gyroOut)) {
            dx += gyroOut[0]
            dy += gyroOut[1]
        }
        val moving = abs(dx) > 0.01f || abs(dy) > 0.01f

        if (camLiftNext) {
            // Ratchet step 2: finger is up this frame; keep collecting movement.
            camLiftNext = false
            camDown = false
            camPendX += dx; camPendY += dy
            return
        }
        if (!camDown) {
            camPendX += dx; camPendY += dy
            if (moving || abs(camPendX) > 0.5f || abs(camPendY) > 0.5f) {
                // Ratchet step 3 / fresh start: touch down at the anchor without moving yet.
                camDown = true
                camOffX = 0f; camOffY = 0f
                camLastMoveMs = nowMs
                ps.touch(SLOT_CAMERA, clampX(cam.x), clampY(cam.y))
            } else {
                camPendX = 0f; camPendY = 0f
            }
            return
        }

        camOffX += camPendX + dx
        camOffY += camPendY + dy
        camPendX = 0f; camPendY = 0f
        if (moving) camLastMoveMs = nowMs

        val dist = sqrt(camOffX * camOffX + camOffY * camOffY)
        if (dist > cam.ratchetRadius) {
            // Ratchet step 1: move to the edge of the circle, lift next frame, carry the overflow.
            val k = cam.ratchetRadius / dist
            val ex = camOffX * k
            val ey = camOffY * k
            camPendX = camOffX - ex
            camPendY = camOffY - ey
            camOffX = ex; camOffY = ey
            camLiftNext = true
        } else if (!moving && nowMs - camLastMoveMs > cam.idleReleaseMs) {
            // Idle: lift and recentre so the finger never rests near an edge.
            camDown = false
            camOffX = 0f; camOffY = 0f
            return
        }
        ps.touch(SLOT_CAMERA, clampX(cam.x + camOffX), clampY(cam.y + camOffY))
    }

    /** Radial deadzone + response curve; returns a vector with magnitude 0..1. */
    private fun radial(x: Float, y: Float, deadzone: Float, curve: Float): Pair<Float, Float> {
        val mag = sqrt(x * x + y * y)
        if (mag <= deadzone || mag == 0f) return 0f to 0f
        val norm = ((mag - deadzone) / (1f - deadzone)).coerceIn(0f, 1f)
        val shaped = if (curve == 1f) norm else norm.pow(curve)
        return (x / mag * shaped) to (y / mag * shaped)
    }

    private fun clampX(x: Float) = x.coerceIn(1f, width - 2f)
    private fun clampY(y: Float) = y.coerceIn(1f, height - 2f)
}
