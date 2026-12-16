package dev.padmapper.input

/**
 * Logical controller buttons. Named after the DualShock 4; other controllers (e.g. Steam
 * Controller 2) map onto the same set (A -> CROSS, B -> CIRCLE, X -> SQUARE, Y -> TRIANGLE, ...).
 */
enum class Button {
    CROSS, CIRCLE, SQUARE, TRIANGLE,
    L1, R1, L2, R2, L3, R3,
    SHARE, OPTIONS, PS, TOUCHPAD,
    DPAD_UP, DPAD_DOWN, DPAD_LEFT, DPAD_RIGHT;

    val mask: Int get() = 1 shl ordinal
}

/**
 * One snapshot of controller input. Sticks are -1..1 (y down = +1, like Android), triggers 0..1.
 * Gyro is delivered separately as samples (see [GyroSink]) so no samples are lost between frames.
 */
class ControllerState {
    var buttons: Int = 0
    var lx = 0f
    var ly = 0f
    var rx = 0f
    var ry = 0f
    var l2 = 0f
    var r2 = 0f
    /** Last gyro reading in deg/s (pitch = x, yaw = y, roll = z) for diagnostics display. */
    var gyroPitch = 0f
    var gyroYaw = 0f
    var gyroRoll = 0f
    var hasGyro = false
    var connected = false

    fun pressed(b: Button) = (buttons and b.mask) != 0

    fun copyFrom(o: ControllerState) {
        buttons = o.buttons; lx = o.lx; ly = o.ly; rx = o.rx; ry = o.ry; l2 = o.l2; r2 = o.r2
        gyroPitch = o.gyroPitch; gyroYaw = o.gyroYaw; gyroRoll = o.gyroRoll
        hasGyro = o.hasGyro; connected = o.connected
    }

    fun clearInputs() {
        buttons = 0; lx = 0f; ly = 0f; rx = 0f; ry = 0f; l2 = 0f; r2 = 0f
        gyroPitch = 0f; gyroYaw = 0f; gyroRoll = 0f
    }
}

/** Receives raw angular velocity samples (deg/s) with the time step they cover (seconds). */
fun interface GyroSink {
    fun onGyro(pitchDps: Float, yawDps: Float, rollDps: Float, dtSec: Float)
}

/** Thread-safe holder written by sources, read by the frame loop and the diagnostics screen. */
class ControllerStateHolder {
    private val state = ControllerState()

    fun update(block: (ControllerState) -> Unit) = synchronized(state) { block(state) }

    fun read(into: ControllerState) = synchronized(state) { into.copyFrom(state) }
}
