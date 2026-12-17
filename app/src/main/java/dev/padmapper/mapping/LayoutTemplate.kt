package dev.padmapper.mapping

import dev.padmapper.display.ScreenSize
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * A layout template as stored on disk (filesDir/profiles/NAME.json and assets/profiles), schema 2.
 *
 * Every coordinate is NORMALIZED to the landscape screen, so one file fits any phone and any
 * One UI resolution:
 *  - `x`, `cancelX`              : 0.0 = left edge, 1.0 = right edge (fraction of the width)
 *  - `y`, `cancelY`              : 0.0 = top edge, 1.0 = bottom edge (fraction of the height)
 *  - `radius`, `ratchetRadius`   : fraction of the screen HEIGHT (the short side), so circles stay round
 *  - `camera.stickSpeed`         : screen heights per second at full stick deflection
 *  - `gyro.hip/adsSensitivity`   : screen heights of camera drag per degree of rotation
 *
 * The nested types are the same as in [MappingConfig]; only the units differ. [CoordinateMapper]
 * turns a template into pixels for the current display (at injection / editing time) and back.
 *
 * Schema 1 files (pixels + referenceWidth/referenceHeight) are still read and migrated by
 * [LayoutCodec].
 */
@Serializable
data class LayoutTemplate(
    val schemaVersion: Int = CURRENT_SCHEMA,
    val name: String,
    val game: String = "",
    val notes: String = "",
    /**
     * Informational: the landscape screen the layout was last edited on. Not used for scaling;
     * only to warn when the current screen has a different aspect ratio (HUDs may move then).
     */
    val authoredWidth: Int? = null,
    val authoredHeight: Int? = null,
    val frameRateHz: Int = 120,
    val triggerThreshold: Float = 0.35f,
    val leftStick: StickZone? = null,
    val camera: CameraZone? = null,
    val gyro: GyroConfig = GyroConfig(enabled = false),
    val buttons: List<ButtonMapping> = emptyList(),
    val smartCast: List<SmartCastMapping> = emptyList(),
) {
    companion object {
        const val CURRENT_SCHEMA = 2
    }

    /** Problems in normalized units. Entries starting with "error:" make the template unusable. */
    fun validate(): List<String> {
        val out = ArrayList<String>()
        if (schemaVersion != CURRENT_SCHEMA) out += "error: schemaVersion must be $CURRENT_SCHEMA"
        if (frameRateHz !in 30..240) out += "error: frameRateHz must be 30..240"
        fun inside(what: String, x: Float, y: Float) {
            if (x !in 0f..1f || y !in 0f..1f) out += "warning: $what ($x, $y) is outside 0.0-1.0 (off screen)"
        }
        fun length(what: String, v: Float, max: Float = 1f) {
            if (v <= 0f || v > max) out += "error: $what must be > 0 and <= $max (fraction of screen height)"
        }
        leftStick?.let { inside("leftStick", it.x, it.y); length("leftStick.radius", it.radius) }
        camera?.let {
            inside("camera", it.x, it.y)
            length("camera.ratchetRadius", it.ratchetRadius)
            if (it.stickSpeed < 0f) out += "error: camera.stickSpeed must be >= 0"
        }
        if (gyro.hipSensitivity < 0 || gyro.adsSensitivity < 0) out += "error: gyro sensitivities must be >= 0"
        buttons.forEachIndexed { i, b -> inside("buttons[$i] ${b.button}", b.x, b.y) }
        smartCast.forEachIndexed { i, s ->
            inside("smartCast[$i] ${s.button}", s.x, s.y)
            length("smartCast[$i].radius", s.radius)
            if (s.cancelX != null && s.cancelY != null) inside("smartCast[$i] cancel", s.cancelX, s.cancelY)
            if ((s.cancelX == null) != (s.cancelY == null)) out += "error: smartCast[$i] needs both cancelX and cancelY"
        }
        val total = 2 + buttons.size + smartCast.size
        if (total > dev.padmapper.inject.PointerState.MAX_SLOTS) out += "error: too many mappings ($total > ${dev.padmapper.inject.PointerState.MAX_SLOTS})"
        return out
    }
}

/** Reads schema 1 (pixels) or 2 (normalized) and always writes schema 2. Pure Kotlin. */
object LayoutCodec {

    private val json = Json {
        ignoreUnknownKeys = false // typos in a hand-edited template should be reported, not ignored
        prettyPrint = true
        encodeDefaults = true
    }

    class Decoded(
        val template: LayoutTemplate,
        /** The schema the text was written in; < 2 means it was migrated from pixels. */
        val sourceSchema: Int,
    ) {
        val migrated: Boolean get() = sourceSchema < LayoutTemplate.CURRENT_SCHEMA
    }

    fun decode(text: String): Decoded {
        val obj = runCatching { json.parseToJsonElement(text).jsonObject }
            .getOrElse { throw IllegalArgumentException("not a JSON layout: ${it.message}", it) }
        val version = obj["schemaVersion"]?.jsonPrimitive?.int
            ?: if ("referenceWidth" in obj) 1 else LayoutTemplate.CURRENT_SCHEMA
        return when {
            version >= LayoutTemplate.CURRENT_SCHEMA -> {
                require(version == LayoutTemplate.CURRENT_SCHEMA) { "layout schema $version is newer than this app supports" }
                Decoded(json.decodeFromString(LayoutTemplate.serializer(), text), version)
            }
            else -> Decoded(CoordinateMapper.toNormalized(MappingConfig.parse(text)), version)
        }
    }

    fun encode(t: LayoutTemplate): String = json.encodeToString(LayoutTemplate.serializer(), t.rounded())

    /** 5 decimals: 0.02 px on a 3120 px wide screen, and readable JSON. */
    private fun r(v: Float): Float = ((v.toDouble() * 100_000).roundToLong() / 100_000.0).toFloat()

    private fun LayoutTemplate.rounded() = copy(
        leftStick = leftStick?.let { it.copy(x = r(it.x), y = r(it.y), radius = r(it.radius)) },
        camera = camera?.let { it.copy(x = r(it.x), y = r(it.y), ratchetRadius = r(it.ratchetRadius), stickSpeed = r(it.stickSpeed)) },
        gyro = gyro.copy(hipSensitivity = r(gyro.hipSensitivity), adsSensitivity = r(gyro.adsSensitivity)),
        buttons = buttons.map { it.copy(x = r(it.x), y = r(it.y)) },
        smartCast = smartCast.map {
            it.copy(x = r(it.x), y = r(it.y), radius = r(it.radius), cancelX = it.cancelX?.let(::r), cancelY = it.cancelY?.let(::r))
        },
    )
}

/**
 * Converts between normalized templates (disk) and pixel layouts ([MappingConfig], used by the
 * injector and the editor). x scales with the width, y with the height, and lengths/speeds with
 * the height. Pure Kotlin, unit-tested.
 */
object CoordinateMapper {

    class Resolved(val config: MappingConfig, val screen: ScreenSize, val messages: List<String>)

    /** Template -> pixels on [screen] (landscape). */
    fun toPixels(t: LayoutTemplate, screen: ScreenSize): Resolved {
        val w = screen.width.toFloat()
        val h = screen.height.toFloat()
        fun X(v: Float) = v * w
        fun Y(v: Float) = v * h
        fun L(v: Float) = v * h
        val cfg = MappingConfig(
            name = t.name,
            game = t.game,
            notes = t.notes,
            referenceWidth = screen.width,
            referenceHeight = screen.height,
            frameRateHz = t.frameRateHz,
            triggerThreshold = t.triggerThreshold,
            leftStick = t.leftStick?.let { it.copy(x = X(it.x), y = Y(it.y), radius = L(it.radius)) },
            camera = t.camera?.let { it.copy(x = X(it.x), y = Y(it.y), ratchetRadius = L(it.ratchetRadius), stickSpeed = L(it.stickSpeed)) },
            gyro = t.gyro.copy(hipSensitivity = L(t.gyro.hipSensitivity), adsSensitivity = L(t.gyro.adsSensitivity)),
            buttons = t.buttons.map { it.copy(x = X(it.x), y = Y(it.y)) },
            smartCast = t.smartCast.map {
                it.copy(x = X(it.x), y = Y(it.y), radius = L(it.radius), cancelX = it.cancelX?.let(::X), cancelY = it.cancelY?.let(::Y))
            },
        )
        val msgs = ArrayList<String>()
        msgs += "Layout resolved for ${screen.width}x${screen.height}"
        val aw = t.authoredWidth
        val ah = t.authoredHeight
        if (aw != null && ah != null && aw > 0 && ah > 0) {
            val a0 = maxOf(aw, ah).toFloat() / minOf(aw, ah)
            val a1 = w / h
            if (abs(a1 - a0) / a0 >= 0.01f) {
                msgs += "warning: layout was made on a %.2f:1 screen, this one is %.2f:1; check button positions in the editor".format(a0, a1)
            }
        }
        return Resolved(cfg, screen, msgs)
    }

    /** Pixels -> template. [cfg] is in the pixel space referenceWidth x referenceHeight. */
    fun toNormalized(cfg: MappingConfig): LayoutTemplate {
        val s = ScreenSize.landscape(cfg.referenceWidth, cfg.referenceHeight)
        require(s.isValid) { "referenceWidth/referenceHeight must be > 0" }
        // Schema 1 allowed a portrait reference; keep x on the first axis like the old scaler did.
        val w = cfg.referenceWidth.toFloat()
        val h = cfg.referenceHeight.toFloat()
        val len = minOf(w, h)
        fun X(v: Float) = v / w
        fun Y(v: Float) = v / h
        fun L(v: Float) = v / len
        return LayoutTemplate(
            name = cfg.name,
            game = cfg.game,
            notes = cfg.notes,
            authoredWidth = s.width,
            authoredHeight = s.height,
            frameRateHz = cfg.frameRateHz,
            triggerThreshold = cfg.triggerThreshold,
            leftStick = cfg.leftStick?.let { it.copy(x = X(it.x), y = Y(it.y), radius = L(it.radius)) },
            camera = cfg.camera?.let { it.copy(x = X(it.x), y = Y(it.y), ratchetRadius = L(it.ratchetRadius), stickSpeed = L(it.stickSpeed)) },
            gyro = cfg.gyro.copy(hipSensitivity = L(cfg.gyro.hipSensitivity), adsSensitivity = L(cfg.gyro.adsSensitivity)),
            buttons = cfg.buttons.map { it.copy(x = X(it.x), y = Y(it.y)) },
            smartCast = cfg.smartCast.map {
                it.copy(x = X(it.x), y = Y(it.y), radius = L(it.radius), cancelX = it.cancelX?.let(::X), cancelY = it.cancelY?.let(::Y))
            },
        )
    }

    /** A pixel layout moved to another screen (e.g. the editor after a resolution switch). */
    fun rescale(cfg: MappingConfig, screen: ScreenSize): MappingConfig =
        if (cfg.referenceWidth == screen.width && cfg.referenceHeight == screen.height) cfg
        else toPixels(toNormalized(cfg), screen).config
}
