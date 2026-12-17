package dev.padmapper.overlay

import dev.padmapper.display.ScreenSize
import dev.padmapper.input.Button
import dev.padmapper.input.ControllerState
import dev.padmapper.mapping.CoordinateMapper
import dev.padmapper.mapping.LayoutCodec
import dev.padmapper.mapping.MappingConfig
import dev.padmapper.mapping.ProfileStore
import dev.padmapper.mapping.TapMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class OverlayEditorTest {

    private fun profile(name: String): MappingConfig {
        val f = listOf(File("src/main/assets/profiles/$name"), File("app/src/main/assets/profiles/$name")).first { it.exists() }
        // Templates are normalized; the editor works in the pixels of the screen (here FHD+).
        return CoordinateMapper.toPixels(LayoutCodec.decode(f.readText()).template, ScreenSize(2340, 1080)).config
    }

    private fun state(block: ControllerState.() -> Unit = {}) = ControllerState().apply(block)

    // ---------------------------------------------------------------- press-to-bind

    @Test
    fun bindsNextPressedButton() {
        val d = BindDetector()
        d.begin(state())
        assertNull(d.poll(state()))
        assertEquals(BindInput.Btn(Button.R1), d.poll(state { buttons = Button.R1.mask }))
        assertFalse(d.isAwaiting)
    }

    @Test
    fun ignoresInputsHeldWhenWaitingStarts() {
        val d = BindDetector()
        d.begin(state { buttons = Button.CROSS.mask; r2 = 1f })
        // Still held: nothing binds.
        assertNull(d.poll(state { buttons = Button.CROSS.mask; r2 = 1f }))
        // A different button binds.
        assertEquals(BindInput.Btn(Button.L1), d.poll(state { buttons = Button.CROSS.mask or Button.L1.mask; r2 = 1f }))
    }

    @Test
    fun heldInputBindsAfterReleaseAndPressAgain() {
        val d = BindDetector()
        d.begin(state { buttons = Button.CROSS.mask })
        assertNull(d.poll(state()))
        assertEquals(BindInput.Btn(Button.CROSS), d.poll(state { buttons = Button.CROSS.mask }))
    }

    @Test
    fun analogTriggersAndSticks() {
        val d = BindDetector()
        d.begin(state())
        assertNull(d.poll(state { l2 = 0.2f }))
        assertEquals(BindInput.Btn(Button.L2), d.poll(state { l2 = 0.9f }))
        d.begin(state())
        assertEquals(BindInput.RightStick, d.poll(state { rx = 0.9f }))
        d.begin(state())
        // A button wins over a stick moved in the same poll.
        assertEquals(BindInput.Btn(Button.DPAD_UP), d.poll(state { lx = 1f; buttons = Button.DPAD_UP.mask }))
    }

    // ---------------------------------------------------------------- layout editing

    @Test
    fun movesAreRoundedAndClampedToBounds() {
        val e = LayoutEditor(profile("pubg.json"))
        val ref = IconRef(IconKind.BUTTON, 0)
        val (x, y) = e.move(ref, 5000f, -20f)
        assertEquals(2340f, x)
        assertEquals(0f, y)
        e.bounds = Bounds(100f, 50f, 2240f, 1000f) // e.g. visible system bars
        val (x2, y2) = e.move(ref, 10.4f, 2000f)
        assertEquals(100f, x2)
        assertEquals(1000f, y2)
        val (x3, y3) = e.move(ref, 1234.6f, 567.2f)
        assertEquals(1235f, x3)
        assertEquals(567f, y3)
        assertTrue(e.dirty)
    }

    @Test
    fun addBindAndRemoveButton() {
        val e = LayoutEditor(profile("mlbb.json"))
        val before = e.config.buttons.size
        val ref = e.add(IconKind.BUTTON, 1170f, 540f)!!
        assertEquals(before + 1, e.config.buttons.size)
        val r = e.bind(ref, BindInput.Btn(Button.R3))
        assertFalse(r.isError)
        assertEquals(Button.R3, e.config.buttons[ref.index].button)
        assertTrue(e.bind(ref, BindInput.LeftStick).isError)
        assertEquals(TapMode.TAP, e.toggleMode(ref))
        e.remove(ref)
        assertEquals(before, e.config.buttons.size)
        assertTrue(e.config.validate().none { it.startsWith("error") })
    }

    @Test
    fun stickIconSwapsZonesWhenOtherStickMoves() {
        val cfg = profile("pubg.json")
        val e = LayoutEditor(cfg)
        val ls = cfg.leftStick!!
        val cam = cfg.camera!!
        val r = e.bind(IconRef(IconKind.MOVE_STICK), BindInput.RightStick)
        assertEquals(IconKind.AIM_STICK, r.ref.kind)
        assertEquals(ls.x, e.config.camera!!.x)
        assertEquals(cam.x, e.config.leftStick!!.x)
        // MLBB has no camera zone: the move zone turns into an aim zone.
        val m = LayoutEditor(profile("mlbb.json"))
        m.bind(IconRef(IconKind.MOVE_STICK), BindInput.RightStick)
        assertNull(m.config.leftStick)
        assertNotNull(m.config.camera)
    }

    @Test
    fun skillCancelPointAndRadius() {
        val e = LayoutEditor(profile("pubg.json"))
        val s = e.add(IconKind.SKILL, 1800f, 900f)!!
        val c = e.ensureCancel(s.index)
        assertEquals(Button.CIRCLE, e.config.smartCast[s.index].cancelButton)
        e.bind(c, BindInput.Btn(Button.SQUARE))
        assertEquals(Button.SQUARE, e.config.smartCast[s.index].cancelButton)
        val r0 = e.config.smartCast[s.index].radius
        e.scaleRadius(s, 1.1f)
        assertTrue(e.config.smartCast[s.index].radius > r0)
        assertTrue(e.icons().any { it.ref == c })
        assertTrue(e.config.validate().none { it.startsWith("error") })
        // Round trip through JSON, as saved to filesDir.
        assertEquals(e.config, MappingConfig.parse(e.config.toJson()))
    }

    @Test
    fun editorSavesNormalizedAndFollowsResolutionChange() {
        val e = LayoutEditor(profile("pubg.json"))
        val ref = IconRef(IconKind.BUTTON, 0)
        e.move(ref, 1170f, 540f) // centre of FHD+
        // Save path: pixels -> 0.0-1.0
        val t = CoordinateMapper.toNormalized(e.config)
        assertEquals(0.5f, t.buttons[0].x, 1e-5f)
        assertEquals(0.5f, t.buttons[0].y, 1e-5f)
        assertEquals(2340, t.authoredWidth)
        // FHD+ -> WQHD+ while editing: same relative place, unsaved edits kept.
        assertTrue(e.resize(ScreenSize(3120, 1440)))
        assertTrue(e.dirty)
        assertEquals(1560f, e.config.buttons[0].x, 0.01f)
        assertEquals(720f, e.config.buttons[0].y, 0.01f)
        assertEquals(3120f, e.bounds.right, 0.01f)
        assertFalse(e.resize(ScreenSize(3120, 1440)))
        // Saved text decodes to the same template.
        val again = LayoutCodec.decode(LayoutCodec.encode(CoordinateMapper.toNormalized(e.config))).template
        assertEquals(0.5f, again.buttons[0].x, 1e-5f)
    }

    @Test
    fun onlyOneMoveAndOneAimStick() {
        val e = LayoutEditor(profile("pubg.json"))
        assertFalse(e.canAdd(IconKind.MOVE_STICK))
        assertFalse(e.canAdd(IconKind.AIM_STICK))
        assertNull(e.add(IconKind.MOVE_STICK, 0f, 0f))
    }

    // ---------------------------------------------------------------- template names

    @Test
    fun templateFileNamesAreSafe() {
        assertEquals("my_pubg_layout", ProfileStore.slugFor("My PUBG layout!"))
        assertEquals("etc_passwd", ProfileStore.slugFor("../../etc/passwd"))
        assertEquals("layout", ProfileStore.slugFor("😀"))
        assertTrue(ProfileStore.slugFor("x".repeat(200)).length <= ProfileStore.MAX_NAME_LENGTH)
        assertNotNull(ProfileStore.checkName("  "))
        assertNull(ProfileStore.checkName("Ranked TPP"))
    }
}
