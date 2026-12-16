package dev.padmapper.inject

import dev.padmapper.inject.PointerState.Companion.ACTION_DOWN
import dev.padmapper.inject.PointerState.Companion.ACTION_MOVE
import dev.padmapper.inject.PointerState.Companion.ACTION_POINTER_DOWN
import dev.padmapper.inject.PointerState.Companion.ACTION_POINTER_UP
import dev.padmapper.inject.PointerState.Companion.ACTION_UP
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PointerStateTest {

    private data class Ev(val action: Int, val ids: List<Int>, val xs: List<Float>)

    private fun events(b: TouchBatch): List<Ev> {
        val out = ArrayList<Ev>()
        var p = 0
        for (e in 0 until b.eventCount) {
            val n = b.pointerCounts[e]
            out += Ev(b.actions[e], (0 until n).map { b.pointerIds[p + it] }, (0 until n).map { b.coords[(p + it) * 2] })
            p += n
        }
        return out
    }

    private fun frame(ps: PointerState, vararg touches: Triple<Int, Float, Float>): List<Ev> {
        val b = TouchBatch()
        ps.beginFrame()
        touches.forEach { ps.touch(it.first, it.second, it.third) }
        ps.endFrame(1000L, b)
        return events(b)
    }

    @Test
    fun tapThenRelease() {
        val ps = PointerState()
        assertEquals(listOf(Ev(ACTION_DOWN, listOf(0), listOf(10f))), frame(ps, Triple(5, 10f, 20f)))
        assertEquals(emptyList<Ev>(), frame(ps, Triple(5, 10f, 20f))) // no movement -> no event
        assertEquals(listOf(Ev(ACTION_UP, listOf(0), listOf(10f))), frame(ps))
    }

    @Test
    fun twoPointersStableIdsAndSingleBatchedMove() {
        val ps = PointerState()
        frame(ps, Triple(0, 100f, 0f))
        val second = frame(ps, Triple(0, 100f, 0f), Triple(1, 500f, 0f))
        assertEquals(1, second.size)
        assertEquals(ACTION_POINTER_DOWN or (1 shl 8), second[0].action)
        assertEquals(listOf(0, 1), second[0].ids)

        val move = frame(ps, Triple(0, 110f, 0f), Triple(1, 510f, 0f))
        assertEquals(listOf(Ev(ACTION_MOVE, listOf(0, 1), listOf(110f, 510f))), move)

        // Release the first finger: POINTER_UP at index 0, the other keeps id 1.
        val up = frame(ps, Triple(1, 520f, 0f))
        assertEquals(ACTION_POINTER_UP or (0 shl 8), up[0].action)
        assertEquals(listOf(0, 1), up[0].ids)
        assertEquals(ACTION_MOVE, up[1].action)
        assertEquals(listOf(1), up[1].ids)

        // A new finger takes the lowest free id (0) again, while slot 1 keeps id 1.
        val again = frame(ps, Triple(1, 520f, 0f), Triple(7, 50f, 0f))
        assertEquals(ACTION_POINTER_DOWN or (0 shl 8), again[0].action)
        assertEquals(listOf(0, 1), again[0].ids)
        assertEquals(listOf(50f, 520f), again[0].xs)

        val end = frame(ps)
        assertEquals(2, end.size)
        assertEquals(ACTION_UP, end.last().action)
        assertEquals(0, ps.activeCount)
    }

    @Test
    fun neverMoreThanTenPointers() {
        val ps = PointerState()
        val touches = (0 until 12).map { Triple(it, it * 10f, 0f) }.toTypedArray()
        val evs = frame(ps, *touches)
        assertEquals(10, evs.size)
        assertEquals(10, ps.activeCount)
        assertTrue(evs.all { it.ids.size <= 10 })
    }
}
