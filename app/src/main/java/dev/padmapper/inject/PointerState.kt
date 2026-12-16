package dev.padmapper.inject

/**
 * Tracks the virtual fingers on screen and turns "where each logical finger should be this frame"
 * into a correctly ordered sequence of MotionEvents.
 *
 * Rules it guarantees (what Android's input pipeline and games expect):
 *  - Each logical slot (left stick, camera, button N, ...) keeps the same pointer id for the whole
 *    life of its touch; ids are the lowest free id 0..9 and are only reused after an UP.
 *  - Only one pointer changes per DOWN/UP event: removals first (ACTION_POINTER_UP, or ACTION_UP
 *    for the last finger), then additions (ACTION_DOWN for the first finger, else
 *    ACTION_POINTER_DOWN). Every event carries all pointers active at that moment.
 *  - Then at most ONE ACTION_MOVE carrying every active pointer, emitted only if something moved.
 *  - Pointers inside an event are ordered by pointer id, so pointer indices are stable too.
 *
 * Not thread-safe: owned by the mapper frame thread.
 */
class PointerState {
    companion object {
        const val MAX_POINTERS = 10
        const val MAX_SLOTS = 64

        // MotionEvent constants copied so this class is plain-JVM unit-testable.
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
        const val ACTION_MOVE = 2
        const val ACTION_CANCEL = 3
        const val ACTION_POINTER_DOWN = 5
        const val ACTION_POINTER_UP = 6
        const val ACTION_POINTER_INDEX_SHIFT = 8
    }

    // Per slot: pointer id or -1, and current position.
    private val slotId = IntArray(MAX_SLOTS) { -1 }
    private val slotX = FloatArray(MAX_SLOTS)
    private val slotY = FloatArray(MAX_SLOTS)

    // Per pointer id: owning slot or -1.
    private val idOwner = IntArray(MAX_POINTERS) { -1 }

    // Desired state for the frame being built.
    private val wantActive = BooleanArray(MAX_SLOTS)
    private val wantX = FloatArray(MAX_SLOTS)
    private val wantY = FloatArray(MAX_SLOTS)

    private var gestureDownTime = 0L

    val activeCount: Int get() = idOwner.count { it >= 0 }

    fun isActive(slot: Int): Boolean = slotId[slot] >= 0

    /** Start describing a frame: every slot is considered released unless [touch] is called. */
    fun beginFrame() {
        wantActive.fill(false)
    }

    /** Request that [slot] has a finger at (x, y) this frame. */
    fun touch(slot: Int, x: Float, y: Float) {
        require(slot in 0 until MAX_SLOTS) { "slot $slot out of range" }
        wantActive[slot] = true
        wantX[slot] = x
        wantY[slot] = y
    }

    /**
     * Diff the requested frame against the current fingers and append the needed events to [out].
     * [now] is SystemClock.uptimeMillis(). Returns true if any event was produced.
     */
    fun endFrame(now: Long, out: TouchBatch): Boolean {
        val before = out.eventCount

        // 1) Releases.
        for (slot in 0 until MAX_SLOTS) {
            val id = slotId[slot]
            if (id >= 0 && !wantActive[slot]) {
                val count = activeCount
                val index = indexOfId(id)
                val action = if (count == 1) ACTION_UP
                else ACTION_POINTER_UP or (index shl ACTION_POINTER_INDEX_SHIFT)
                if (!out.beginEvent(action, gestureDownTime)) break
                appendAllPointers(out)
                idOwner[id] = -1
                slotId[slot] = -1
            }
        }

        // 2) New touches (placed at their requested position; no implicit move this frame).
        var moved = false
        for (slot in 0 until MAX_SLOTS) {
            if (!wantActive[slot]) continue
            if (slotId[slot] >= 0) {
                if (slotX[slot] != wantX[slot] || slotY[slot] != wantY[slot]) moved = true
                continue
            }
            val id = lowestFreeId()
            if (id < 0) continue // more than 10 fingers requested: drop extras
            val wasEmpty = activeCount == 0
            if (wasEmpty) gestureDownTime = now
            idOwner[id] = slot
            slotId[slot] = id
            slotX[slot] = wantX[slot]
            slotY[slot] = wantY[slot]
            val action = if (wasEmpty) ACTION_DOWN
            else ACTION_POINTER_DOWN or (indexOfId(id) shl ACTION_POINTER_INDEX_SHIFT)
            if (!out.beginEvent(action, gestureDownTime)) break
            appendAllPointers(out)
        }

        // 3) One batched MOVE with every active pointer.
        if (moved) {
            for (slot in 0 until MAX_SLOTS) {
                if (slotId[slot] >= 0 && wantActive[slot]) {
                    slotX[slot] = wantX[slot]
                    slotY[slot] = wantY[slot]
                }
            }
            if (out.beginEvent(ACTION_MOVE, gestureDownTime)) appendAllPointers(out)
        }
        return out.eventCount > before
    }

    /** Lift every finger (e.g. on stop). */
    fun releaseAll(now: Long, out: TouchBatch) {
        beginFrame()
        endFrame(now, out)
    }

    /** Forget all fingers without emitting events (after the injector process died). */
    fun reset() {
        slotId.fill(-1)
        idOwner.fill(-1)
    }

    private fun lowestFreeId(): Int {
        for (id in 0 until MAX_POINTERS) if (idOwner[id] < 0) return id
        return -1
    }

    /** Index of a pointer id inside events, where pointers are ordered by id. */
    private fun indexOfId(id: Int): Int {
        var index = 0
        for (other in 0 until id) if (idOwner[other] >= 0) index++
        return index
    }

    private fun appendAllPointers(out: TouchBatch) {
        for (id in 0 until MAX_POINTERS) {
            val slot = idOwner[id]
            if (slot >= 0) out.addPointer(id, slotX[slot], slotY[slot])
        }
    }
}
