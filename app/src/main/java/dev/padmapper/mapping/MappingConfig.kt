package dev.padmapper.mapping

import dev.padmapper.input.Button
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A touch layout in PIXELS for one concrete landscape screen of [referenceWidth] x [referenceHeight].
 * This is what the injector ([ZoneMapper]) and the overlay editor work with.
 *
 * Since schema 2 layouts are stored NORMALIZED (0.0-1.0) as [LayoutTemplate]; a MappingConfig is
 * made from one for the current display with [CoordinateMapper.toPixels] and turned back with
 * [CoordinateMapper.toNormalized] when saved. [parse] only reads old schema 1 (pixel) files, which
 * [LayoutCodec] migrates.
 */
@Serializable
data class MappingConfig(
    val schemaVersion: Int = 1,
    val name: String,
    val game: String = "",
    val notes: String = "",
    val referenceWidth: Int,
    val referenceHeight: Int,
    /** Frame loop rate for injected touch updates. 120 matches a 120 Hz panel. */
    val frameRateHz: Int = 120,
    /** Analog L2/R2 travel (0..1) that counts as "pressed". */
    val triggerThreshold: Float = 0.35f,
    val leftStick: StickZone? = null,
    val camera: CameraZone? = null,
    val gyro: GyroConfig = GyroConfig(enabled = false),
    val buttons: List<ButtonMapping> = emptyList(),
    val smartCast: List<SmartCastMapping> = emptyList(),
) {
    companion object {
        val json = Json {
            ignoreUnknownKeys = false // typos in a hand-edited profile should be reported, not ignored
            prettyPrint = true
            encodeDefaults = true
        }

        fun parse(text: String): MappingConfig = json.decodeFromString(serializer(), text)
    }

    fun toJson(): String = json.encodeToString(serializer(), this)

    /** Returns human-readable problems. Entries starting with "error:" make the profile unusable. */
    fun validate(): List<String> {
        val out = ArrayList<String>()
        if (referenceWidth <= 0 || referenceHeight <= 0) out += "error: referenceWidth/referenceHeight must be > 0"
        if (referenceHeight > referenceWidth) out += "warning: reference size is portrait; profiles are expected in landscape (width > height)"
        if (frameRateHz !in 30..240) out += "error: frameRateHz must be 30..240"
        fun inside(what: String, x: Float, y: Float) {
            if (x < 0 || y < 0 || x > referenceWidth || y > referenceHeight) {
                out += "warning: $what ($x, $y) is outside ${referenceWidth}x$referenceHeight"
            }
        }
        leftStick?.let {
            inside("leftStick", it.x, it.y)
            if (it.radius <= 0) out += "error: leftStick.radius must be > 0"
        }
        camera?.let {
            inside("camera anchor", it.x, it.y)
            if (it.ratchetRadius <= 0) out += "error: camera.ratchetRadius must be > 0"
        }
        if (gyro.hipSensitivity < 0 || gyro.adsSensitivity < 0) out += "error: gyro sensitivities must be >= 0"
        if (gyro.enabled && camera == null) out += "warning: gyro is enabled but there is no camera zone to drag"
        buttons.forEachIndexed { i, b -> inside("buttons[$i] ${b.button}", b.x, b.y) }
        smartCast.forEachIndexed { i, s ->
            inside("smartCast[$i] ${s.button}", s.x, s.y)
            if (s.radius <= 0) out += "error: smartCast[$i].radius must be > 0"
            if ((s.cancelX == null) != (s.cancelY == null)) out += "error: smartCast[$i] needs both cancelX and cancelY"
        }
        val total = 2 + buttons.size + smartCast.size
        if (total > dev.padmapper.inject.PointerState.MAX_SLOTS) out += "error: too many mappings ($total > ${dev.padmapper.inject.PointerState.MAX_SLOTS})"
        val castButtons = smartCast.map { it.button }.toSet()
        buttons.filter { it.button in castButtons }.forEach { out += "warning: ${it.button} is both a tap button and a smart-cast button" }
        return out
    }
}

/** Virtual analog stick: finger goes down at (x, y) and is dragged up to [radius] px. */
@Serializable
data class StickZone(
    val x: Float,
    val y: Float,
    val radius: Float,
    val deadzone: Float = 0.12f,
)

/**
 * The camera finger, shared by the right stick and the gyro (one pointer, so they never fight
 * over pointer ids). It goes down at the anchor, is dragged by stick + gyro, and is lifted and
 * re-centred ("ratchet") when it gets [ratchetRadius] px away, so it never hits a screen edge.
 */
@Serializable
data class CameraZone(
    val x: Float,
    val y: Float,
    val ratchetRadius: Float = 300f,
    /** Drag speed at full right-stick deflection: px/s here, screen heights/s in a [LayoutTemplate]. */
    val stickSpeed: Float = 1400f,
    val stickDeadzone: Float = 0.12f,
    /** Response curve exponent for the right stick (1 = linear). */
    val stickCurve: Float = 1.6f,
    val invertStickY: Boolean = false,
    /** Lift the camera finger after this long without movement. */
    val idleReleaseMs: Int = 250,
)

@Serializable
enum class AdsMode { HOLD, TOGGLE }

@Serializable
enum class YawAxis { YAW, ROLL }

@Serializable
data class GyroConfig(
    val enabled: Boolean = true,
    /** Look-around mode: gyro always moves the camera. If false, gyro only works while ADS. */
    val alwaysOn: Boolean = true,
    /** Optional button that flips [alwaysOn] at runtime. */
    val toggleButton: Button? = null,
    /** Camera-finger travel per degree of rotation: px here, screen heights in a [LayoutTemplate]. */
    val hipSensitivity: Float = 10f,
    val adsSensitivity: Float = 5f,
    val adsButton: Button? = Button.L2,
    val adsMode: AdsMode = AdsMode.HOLD,
    /** Angular speeds below this (deg/s) are ignored; ramps in smoothly up to 2x. */
    val deadzoneDps: Float = 1.0f,
    /** Below this speed (deg/s) input is smoothed; above it is passed through directly. */
    val smoothingThresholdDps: Float = 8f,
    val smoothingTimeMs: Float = 40f,
    /** Slowly learn the controller's resting bias while it is still. */
    val autoCalibrate: Boolean = true,
    val yawAxis: YawAxis = YawAxis.YAW,
    /** Extra roll added to the horizontal axis (0 = none, 1 = equal to yaw). */
    val rollMix: Float = 0f,
    val invertX: Boolean = false,
    val invertY: Boolean = false,
)

@Serializable
enum class TapMode {
    /** Finger stays down while the button is held. */
    HOLD,
    /** A short tap of [ButtonMapping.tapMs] on press. */
    TAP,
}

@Serializable
data class ButtonMapping(
    val button: Button,
    val x: Float,
    val y: Float,
    val mode: TapMode = TapMode.HOLD,
    val tapMs: Int = 60,
    val label: String = "",
)

/**
 * MOBA smart cast: holding [button] puts a finger on the skill icon; the right stick drags it up
 * to [radius] px to aim; releasing the button lifts the finger (casts). If [cancelButton] is
 * pressed while aiming, the finger moves to (cancelX, cancelY) and is released there instead.
 */
@Serializable
data class SmartCastMapping(
    val button: Button,
    val x: Float,
    val y: Float,
    val radius: Float,
    val deadzone: Float = 0.2f,
    val cancelButton: Button? = null,
    val cancelX: Float? = null,
    val cancelY: Float? = null,
    val label: String = "",
)
