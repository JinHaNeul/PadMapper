package dev.padmapper.mapping

import dev.padmapper.input.GyroSink
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Turns gyro samples into camera-finger travel.
 *
 * Per sample (on the controller thread, at the controller's own rate, e.g. 250 Hz):
 *   1. optional bias learning while the controller is still (auto-calibrate);
 *   2. axis selection (yaw or roll for horizontal, pitch for vertical) and inversion;
 *   3. deadzone with a smooth ramp (no step at the threshold);
 *   4. soft-tiered smoothing: slow movements are low-pass filtered (removes hand jitter), fast
 *      movements pass straight through (no added lag on flicks);
 *   5. integration: angular velocity x dt = degrees, accumulated until the frame loop drains it.
 * The frame loop then multiplies by hip or ADS sensitivity (px per degree), so switching to ADS
 * takes effect immediately.
 */
class GyroProcessor : GyroSink {

    @Volatile private var cfg = GyroConfig(enabled = false)

    private var accX = 0.0 // degrees, + = finger moves right
    private var accY = 0.0 // degrees, + = finger moves down
    private var smoothX = 0f
    private var smoothY = 0f
    private val bias = FloatArray(3)
    private var stillTime = 0f

    @Synchronized
    fun configure(config: GyroConfig) {
        cfg = config
        reset()
    }

    @Synchronized
    fun reset() {
        accX = 0.0; accY = 0.0; smoothX = 0f; smoothY = 0f
    }

    @Synchronized
    override fun onGyro(pitchDps: Float, yawDps: Float, rollDps: Float, dtSec: Float) {
        val c = cfg
        if (!c.enabled || dtSec <= 0f) return
        var p = pitchDps - bias[0]
        var yw = yawDps - bias[1]
        var r = rollDps - bias[2]

        if (c.autoCalibrate) {
            val m = maxOf(abs(p), abs(yw), abs(r))
            if (m < STILL_DPS) {
                stillTime += dtSec
                if (stillTime > STILL_SECONDS) {
                    val k = (dtSec / BIAS_TIME_CONSTANT).coerceAtMost(1f)
                    bias[0] += p * k; bias[1] += yw * k; bias[2] += r * k
                }
            } else {
                stillTime = 0f
            }
            p = pitchDps - bias[0]; yw = yawDps - bias[1]; r = rollDps - bias[2]
        }

        // DS4 rotation sign -> screen: turning the controller left (positive yaw) should move the
        // camera finger left (-x); tilting the top up (positive pitch) should move the finger up (-y).
        var h = when (c.yawAxis) {
            YawAxis.YAW -> yw + c.rollMix * r
            YawAxis.ROLL -> r
        }
        var v = p
        h = -h
        v = -v
        if (c.invertX) h = -h
        if (c.invertY) v = -v

        // Deadzone with a linear ramp from dz to 2*dz.
        val mag = sqrt(h * h + v * v)
        val dz = c.deadzoneDps
        if (dz > 0f) {
            val f = ((mag - dz) / dz).coerceIn(0f, 1f)
            h *= f; v *= f
        }

        // Soft-tiered smoothing.
        val alpha = if (c.smoothingTimeMs <= 0f) 1f else 1f - exp(-dtSec * 1000f / c.smoothingTimeMs)
        smoothX += (h - smoothX) * alpha
        smoothY += (v - smoothY) * alpha
        val thr = c.smoothingThresholdDps
        val direct = if (thr <= 0f) 1f else ((mag - thr * 0.5f) / (thr * 0.5f)).coerceIn(0f, 1f)
        val outX = h * direct + smoothX * (1f - direct)
        val outY = v * direct + smoothY * (1f - direct)

        accX += outX * dtSec
        accY += outY * dtSec
    }

    /**
     * Take the accumulated rotation since the last call, scaled to pixels.
     * Returns false (and discards the rotation) when the gyro is not driving the camera.
     */
    @Synchronized
    fun drain(sensitivityPxPerDeg: Float, active: Boolean, out: FloatArray): Boolean {
        val dx = accX; val dy = accY
        accX = 0.0; accY = 0.0
        if (!active || !cfg.enabled) {
            out[0] = 0f; out[1] = 0f
            return false
        }
        out[0] = (dx * sensitivityPxPerDeg).toFloat()
        out[1] = (dy * sensitivityPxPerDeg).toFloat()
        return true
    }

    private companion object {
        const val STILL_DPS = 2.5f
        const val STILL_SECONDS = 0.5f
        const val BIAS_TIME_CONSTANT = 2f
    }
}
