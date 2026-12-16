package dev.padmapper.mapping

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Scales a profile from its reference resolution to the real (landscape) display size.
 * x scales by width ratio, y by height ratio; radii and speeds by the geometric mean.
 */
object DisplayScaler {

    class Result(val config: MappingConfig, val width: Int, val height: Int, val messages: List<String>)

    fun scale(cfg: MappingConfig, displayW: Int, displayH: Int): Result {
        // Games run in landscape; the logical display size is landscape while they are in front.
        val w = max(displayW, displayH)
        val h = min(displayW, displayH)
        val sx = w.toFloat() / cfg.referenceWidth
        val sy = h.toFloat() / cfg.referenceHeight
        val s = sqrt(sx * sy)
        val msgs = ArrayList<String>()
        val refAspect = cfg.referenceWidth.toFloat() / cfg.referenceHeight
        val aspect = w.toFloat() / h
        if (w == cfg.referenceWidth && h == cfg.referenceHeight) {
            msgs += "Display ${w}x$h matches the profile reference resolution"
        } else if (abs(aspect - refAspect) / refAspect < 0.01f) {
            msgs += "Display ${w}x$h differs from profile reference ${cfg.referenceWidth}x${cfg.referenceHeight}: same aspect ratio, scaled x%.3f".format(sx)
        } else {
            msgs += "warning: display ${w}x$h (aspect %.3f) does not match profile reference ${cfg.referenceWidth}x${cfg.referenceHeight} (aspect %.3f); positions are stretched per axis and may miss buttons".format(aspect, refAspect)
        }
        if (displayH > displayW) {
            msgs += "warning: display is currently portrait; coordinates assume the game is in landscape"
        }

        fun X(v: Float) = v * sx
        fun Y(v: Float) = v * sy
        val c = cfg.copy(
            referenceWidth = w,
            referenceHeight = h,
            leftStick = cfg.leftStick?.let { it.copy(x = X(it.x), y = Y(it.y), radius = it.radius * s) },
            camera = cfg.camera?.let {
                it.copy(x = X(it.x), y = Y(it.y), ratchetRadius = it.ratchetRadius * s, stickSpeed = it.stickSpeed * s)
            },
            gyro = cfg.gyro.copy(hipSensitivity = cfg.gyro.hipSensitivity * s, adsSensitivity = cfg.gyro.adsSensitivity * s),
            buttons = cfg.buttons.map { it.copy(x = X(it.x), y = Y(it.y)) },
            smartCast = cfg.smartCast.map {
                it.copy(
                    x = X(it.x), y = Y(it.y), radius = it.radius * s,
                    cancelX = it.cancelX?.let(::X), cancelY = it.cancelY?.let(::Y),
                )
            },
        )
        return Result(c, w, h, msgs)
    }
}
