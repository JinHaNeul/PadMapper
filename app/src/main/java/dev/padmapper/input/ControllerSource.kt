package dev.padmapper.input

/**
 * A pluggable controller input backend (DualShock 4 via Android sensors + accessibility,
 * DualShock 4 via USB HID, later Steam Controller 2 via USB / BLE).
 *
 * A source writes buttons/sticks into [ControllerStateHolder] and pushes gyro samples to [GyroSink]
 * from its own thread. It must not touch the injection layer.
 */
interface ControllerSource {
    /** Short id for logs and settings, e.g. "ds4-sensor", "ds4-usb-hid". */
    val id: String

    /** Human readable description of what is currently in use (for the UI / diagnostics). */
    val description: String

    /** True if the source currently delivers gyro samples. */
    val providesGyro: Boolean

    /**
     * Start delivering input. Returns false (after logging why to DiagLog) if this source cannot
     * run right now, so the caller can fall back to another source.
     */
    fun start(state: ControllerStateHolder, gyro: GyroSink): Boolean

    fun stop()
}
