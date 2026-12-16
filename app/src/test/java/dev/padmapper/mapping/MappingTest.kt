package dev.padmapper.mapping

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

    private fun profile(name: String): MappingConfig {
        // Unit tests run with the module directory as working dir.
        val f = listOf(File("src/main/assets/profiles/$name"), File("app/src/main/assets/profiles/$name")).first { it.exists() }
        return MappingConfig.parse(f.readText())
    }

    @Test
    fun bundledProfilesParseAndValidate() {
        for (n in listOf("pubg.json", "mlbb.json")) {
            val c = profile(n)
            val errors = c.validate().filter { it.startsWith("error") }
            assertTrue("$n: $errors", errors.isEmpty())
            assertEquals(2340, c.referenceWidth)
            // Round trip
            assertEquals(c, MappingConfig.parse(c.toJson()))
        }
    }

    @Test
    fun scalesFhdProfileToQhd() {
        val r = DisplayScaler.scale(profile("pubg.json"), 1440, 3120) // portrait-reported size
        assertEquals(3120, r.width)
        assertEquals(1440, r.height)
        assertEquals(380f * 3120 / 2340, r.config.leftStick!!.x, 0.01f)
        assertFalse(r.messages.any { it.startsWith("warning: display") && "aspect" in it })
    }

    @Test
    fun warnsOnAspectMismatch() {
        val r = DisplayScaler.scale(profile("pubg.json"), 2400, 1080)
        assertTrue(r.messages.any { it.startsWith("warning") })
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
