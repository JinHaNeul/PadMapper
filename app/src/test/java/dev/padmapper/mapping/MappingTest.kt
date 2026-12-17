package dev.padmapper.mapping

import dev.padmapper.display.ScreenSize
import dev.padmapper.input.Button
import dev.padmapper.input.ControllerState
import dev.padmapper.inject.PointerState
import dev.padmapper.inject.TouchBatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MappingTest {

    private fun template(name: String): LayoutTemplate {
        // Unit tests run with the module directory as working dir.
        val f = listOf(File("src/main/assets/profiles/$name"), File("app/src/main/assets/profiles/$name")).first { it.exists() }
        return LayoutCodec.decode(f.readText()).template
    }

    @Test
    fun bundledTemplatesAreNormalizedAndValid() {
        for (n in listOf("pubg.json", "mlbb.json")) {
            val t = template(n)
            assertEquals(2, t.schemaVersion)
            val problems = t.validate()
            assertTrue("$n: $problems", problems.isEmpty())
            val xs = t.buttons.map { it.x } + t.smartCast.map { it.x } + listOfNotNull(t.leftStick?.x, t.camera?.x)
            val ys = t.buttons.map { it.y } + t.smartCast.map { it.y } + listOfNotNull(t.leftStick?.y, t.camera?.y)
            assertTrue(xs.all { it in 0f..1f } && ys.all { it in 0f..1f })
            // Round trip
            assertEquals(t, LayoutCodec.decode(LayoutCodec.encode(t)).template)
            // Resolved to pixels it is a valid injector layout.
            val px = CoordinateMapper.toPixels(t, ScreenSize(2340, 1080)).config
            assertTrue(px.validate().none { it.startsWith("error") })
        }
    }

    @Test
    fun resolvesToFhdAndQhdPixels() {
        val t = template("pubg.json")
        val fhd = CoordinateMapper.toPixels(t, ScreenSize(2340, 1080)).config
        assertEquals(380f, fhd.leftStick!!.x, 0.05f)
        assertEquals(770f, fhd.leftStick!!.y, 0.05f)
        assertEquals(170f, fhd.leftStick!!.radius, 0.05f)
        assertEquals(10f, fhd.gyro.hipSensitivity, 0.01f)
        val qhd = CoordinateMapper.toPixels(t, ScreenSize.landscape(1440, 3120)) // portrait-reported size
        assertEquals(3120, qhd.config.referenceWidth)
        assertEquals(1440, qhd.config.referenceHeight)
        assertEquals(380f * 3120 / 2340, qhd.config.leftStick!!.x, 0.1f)
        assertEquals(170f * 1440 / 1080, qhd.config.leftStick!!.radius, 0.1f)
        assertFalse(qhd.messages.any { it.startsWith("warning") })
    }

    @Test
    fun warnsOnAspectMismatch() {
        val r = CoordinateMapper.toPixels(template("pubg.json"), ScreenSize(2400, 1080))
        assertTrue(r.messages.any { it.startsWith("warning") })
    }

    @Test
    fun legacyPixelTemplateIsMigrated() {
        val legacy = """
            { "schemaVersion": 1, "name": "old", "referenceWidth": 2340, "referenceHeight": 1080,
              "leftStick": { "x": 1170, "y": 540, "radius": 108 },
              "buttons": [ { "button": "CROSS", "x": 2340, "y": 0 } ],
              "smartCast": [ { "button": "L1", "x": 585, "y": 270, "radius": 216, "cancelX": 0, "cancelY": 1080 } ] }
        """.trimIndent()
        val d = LayoutCodec.decode(legacy)
        assertTrue(d.migrated)
        val t = d.template
        assertEquals(2, t.schemaVersion)
        assertEquals(0.5f, t.leftStick!!.x, 1e-6f)
        assertEquals(0.5f, t.leftStick!!.y, 1e-6f)
        assertEquals(0.1f, t.leftStick!!.radius, 1e-6f)
        assertEquals(1f, t.buttons[0].x, 1e-6f)
        assertEquals(0.25f, t.smartCast[0].x, 1e-6f)
        assertEquals(1f, t.smartCast[0].cancelY!!, 1e-6f)
        // Written back it is schema 2 and is not migrated again.
        val text = LayoutCodec.encode(t)
        assertFalse("referenceWidth" in text)
        assertFalse(LayoutCodec.decode(text).migrated)
    }

    @Test
    fun rejectsNewerSchemaAndBadLengths() {
        assertTrue(runCatching { LayoutCodec.decode("""{ "schemaVersion": 3, "name": "x" }""") }.isFailure)
        val bad = LayoutTemplate(name = "x", leftStick = StickZone(0.5f, 0.5f, radius = 0f))
        assertTrue(bad.validate().any { it.startsWith("error") })
    }

    private fun run(mapper: ZoneMapper, ps: PointerState, s: ControllerState, t: Long): TouchBatch {
        val b = TouchBatch()
        ps.beginFrame()
        mapper.frame(s, t, 1f / 120f, ps)
        ps.endFrame(t, b)
        return b
    }

    @Test
    fun cameraFingerRatchetsInsteadOfHittingTheEdge() {
        val cfg = MappingConfig(
            name = "t", referenceWidth = 2340, referenceHeight = 1080,
            camera = CameraZone(x = 1600f, y = 500f, ratchetRadius = 100f, stickSpeed = 2400f, stickCurve = 1f, stickDeadzone = 0f),
            gyro = GyroConfig(enabled = false),
        )
        val ps = PointerState()
        val mapper = ZoneMapper(cfg, GyroProcessor())
        val s = ControllerState().apply { connected = true; rx = 1f }
        var lifts = 0
        var maxX = 0f
        var t = 0L
        repeat(120) {
            t += 8
            val b = run(mapper, ps, s, t)
            for (e in 0 until b.eventCount) if (b.actions[e] == PointerState.ACTION_UP) lifts++
            for (p in 0 until b.pointerTotal) maxX = maxOf(maxX, b.coords[p * 2])
        }
        assertTrue("expected ratchet lifts, got $lifts", lifts >= 5)
        assertTrue("finger left the ratchet circle: $maxX", maxX <= 1600f + 100f + 0.01f)
    }

    @Test
    fun smartCastTouchesIconThenAimsWithRightStick() {
        val cfg = MappingConfig(
            name = "t", referenceWidth = 2340, referenceHeight = 1080,
            smartCast = listOf(SmartCastMapping(Button.L1, 1800f, 900f, radius = 200f, deadzone = 0f)),
        )
        val ps = PointerState()
        val mapper = ZoneMapper(cfg, GyroProcessor())
        val s = ControllerState().apply { connected = true; buttons = Button.L1.mask; rx = 1f }
        val first = run(mapper, ps, s, 10)
        assertEquals(PointerState.ACTION_DOWN, first.actions[0])
        assertEquals(1800f, first.coords[0], 0.01f)
        val aim = run(mapper, ps, s, 20)
        assertEquals(PointerState.ACTION_MOVE, aim.actions[0])
        assertEquals(2000f, aim.coords[0], 0.01f)
        s.buttons = 0
        val release = run(mapper, ps, s, 30)
        assertEquals(PointerState.ACTION_UP, release.actions[0])
        assertEquals(2000f, release.coords[0], 0.01f)
    }

    @Test
    fun gyroUsesAdsSensitivityWhileL2Held() {
        val g = GyroConfig(hipSensitivity = 10f, adsSensitivity = 2f, deadzoneDps = 0f, smoothingThresholdDps = 0f, autoCalibrate = false)
        val proc = GyroProcessor().apply { configure(g) }
        val out = FloatArray(2)
        proc.onGyro(0f, -90f, 0f, 0.1f) // 9 degrees of right turn
        assertTrue(proc.drain(10f, true, out))
        assertEquals(90f, out[0], 0.01f)
        proc.onGyro(0f, -90f, 0f, 0.1f)
        proc.drain(2f, true, out)
        assertEquals(18f, out[0], 0.01f)
    }

    @Test
    fun gyroDeadzoneSuppressesDrift() {
        val proc = GyroProcessor().apply { configure(GyroConfig(deadzoneDps = 1f, autoCalibrate = false)) }
        val out = FloatArray(2)
        repeat(100) { proc.onGyro(0.5f, 0.5f, 0f, 0.004f) }
        proc.drain(10f, true, out)
        assertEquals(0f, out[0], 1e-4f)
        assertEquals(0f, out[1], 1e-4f)
    }
}
