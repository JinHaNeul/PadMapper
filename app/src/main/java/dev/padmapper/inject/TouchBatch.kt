package dev.padmapper.inject

/**
 * A reusable, allocation-light buffer of touch MotionEvents to send in one binder call.
 * Mirrors the flattened layout expected by [IInjectorService.injectBatch].
 */
class TouchBatch(maxEvents: Int = 32, maxPointersTotal: Int = 32 * PointerState.MAX_POINTERS) {
    val actions = IntArray(maxEvents)
    val pointerCounts = IntArray(maxEvents)
    val downTimes = LongArray(maxEvents)
    val pointerIds = IntArray(maxPointersTotal)
    val coords = FloatArray(maxPointersTotal * 2)

    var eventCount = 0
        private set
    var pointerTotal = 0
        private set

    fun clear() {
        eventCount = 0
        pointerTotal = 0
    }

    val isEmpty: Boolean get() = eventCount == 0

    fun beginEvent(action: Int, downTime: Long): Boolean {
        if (eventCount >= actions.size) return false
        actions[eventCount] = action
        pointerCounts[eventCount] = 0
        downTimes[eventCount] = downTime
        eventCount++
        return true
    }

    fun addPointer(id: Int, x: Float, y: Float) {
        if (pointerTotal >= pointerIds.size) return
        pointerIds[pointerTotal] = id
        coords[pointerTotal * 2] = x
        coords[pointerTotal * 2 + 1] = y
        pointerTotal++
        pointerCounts[eventCount - 1]++
    }

}
