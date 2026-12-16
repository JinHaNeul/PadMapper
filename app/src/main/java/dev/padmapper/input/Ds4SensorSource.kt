package dev.padmapper.input

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.input.InputManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.InputDevice
import dev.padmapper.util.DiagLog

/**
 * DualShock 4 through the normal Android input stack (works over Bluetooth and USB):
 *  - gyro: InputDevice.getSensorManager() (API 31+), available when the kernel driver
 *    (hid-playstation / hid-sony) exposes the DS4 "Motion Sensors" device to Android;
 *  - buttons/sticks: [GamepadAccessibilityService], because a background app does not get key or
 *    joystick events otherwise.
 */
class Ds4SensorSource(private val context: Context) : ControllerSource {

    companion object {
        fun findDs4InputDevice(): InputDevice? = InputDevice.getDeviceIds().asList()
            .mapNotNull { InputDevice.getDevice(it) }
            .firstOrNull { d ->
                d.vendorId == Ds4ReportParser.SONY_VID && d.productId in Ds4ReportParser.DS4_PIDS &&
                    ((d.sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
                        (d.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD)
            }

        /** Any gamepad, for non-Sony controllers in this mode (no gyro expected). */
        fun findAnyGamepad(): InputDevice? = InputDevice.getDeviceIds().asList()
            .mapNotNull { InputDevice.getDevice(it) }
            .firstOrNull { d -> !d.isVirtual && (d.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD }

        fun gyroSensorOf(device: InputDevice?): Sensor? =
            runCatching { device?.sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) }.getOrNull()
    }

    override val id = "ds4-sensor"
    override var description = "DualShock 4 (Android input + sensors)"
        private set
    override var providesGyro = false
        private set

    private var sensorThread: HandlerThread? = null
    private var sensorManager: SensorManager? = null
    private var listener: SensorEventListener? = null
    private var deviceListener: InputManager.InputDeviceListener? = null
    private var holder: ControllerStateHolder? = null
    private var gyroSink: GyroSink? = null

    override fun start(state: ControllerStateHolder, gyro: GyroSink): Boolean {
        if (!GamepadAccessibilityService.isConnected) {
            DiagLog.w("Sensor source: accessibility service is not enabled, so buttons/sticks cannot be read while a game is in front")
            return false
        }
        holder = state
        gyroSink = gyro
        GamepadAccessibilityService.route(state)

        val thread = HandlerThread("ds4-sensor", Process.THREAD_PRIORITY_URGENT_DISPLAY).also { it.start() }
        sensorThread = thread
        attachGyro(Handler(thread.looper))

        // Re-attach the gyro if the controller reconnects.
        val im = context.getSystemService(InputManager::class.java)
        val dl = object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(deviceId: Int) {
                if (!providesGyro) attachGyro(Handler(thread.looper))
            }
            override fun onInputDeviceRemoved(deviceId: Int) {
                if (findDs4InputDevice() == null && findAnyGamepad() == null) {
                    DiagLog.w("Controller disconnected")
                    detachGyro()
                    state.update { it.connected = false; it.clearInputs() }
                }
            }
            override fun onInputDeviceChanged(deviceId: Int) = Unit
        }
        im.registerInputDeviceListener(dl, Handler(thread.looper))
        deviceListener = dl
        return true
    }

    private fun attachGyro(handler: Handler) {
        detachGyro()
        val dev = findDs4InputDevice() ?: findAnyGamepad()
        if (dev == null) {
            DiagLog.w("Sensor source: no controller connected yet")
            description = "Gamepad via accessibility (waiting for controller)"
            return
        }
        val sm = runCatching { dev.sensorManager }.getOrNull()
        val sensor = runCatching { sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) }.getOrNull()
        if (sm == null || sensor == null) {
            DiagLog.w("Sensor source: '${dev.name}' exposes no gyroscope through InputDevice.getSensorManager() - use USB HID mode for gyro")
            description = "${dev.name} (accessibility, no gyro)"
            providesGyro = false
            holder?.update { it.hasGyro = false; it.connected = true }
            return
        }
        val sink = gyroSink ?: return
        val l = object : SensorEventListener {
            private var lastTs = 0L
            override fun onSensorChanged(e: SensorEvent) {
                val dt = if (lastTs == 0L) 0f else ((e.timestamp - lastTs) / 1e9f)
                lastTs = e.timestamp
                // rad/s -> deg/s. Kernel ABS_RX/RY/RZ = pitch/yaw/roll map to sensor x/y/z.
                val pitch = Math.toDegrees(e.values[0].toDouble()).toFloat()
                val yaw = Math.toDegrees(e.values[1].toDouble()).toFloat()
                val roll = Math.toDegrees(e.values[2].toDouble()).toFloat()
                holder?.update { it.gyroPitch = pitch; it.gyroYaw = yaw; it.gyroRoll = roll }
                if (dt > 0f && dt < 0.1f) sink.onGyro(pitch, yaw, roll, dt)
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        if (sm.registerListener(l, sensor, SensorManager.SENSOR_DELAY_FASTEST, handler)) {
            sensorManager = sm
            listener = l
            providesGyro = true
            description = "${dev.name} (accessibility + InputDevice gyro)"
            holder?.update { it.hasGyro = true; it.connected = true }
            DiagLog.i("Sensor source: gyro via InputDevice.getSensorManager() on '${dev.name}' (${sensor.name})")
        } else {
            DiagLog.w("Sensor source: registerListener for the controller gyro failed")
        }
    }

    private fun detachGyro() {
        val sm = sensorManager
        val l = listener
        if (sm != null && l != null) runCatching { sm.unregisterListener(l) }
        sensorManager = null
        listener = null
        providesGyro = false
    }

    override fun stop() {
        GamepadAccessibilityService.route(null)
        detachGyro()
        deviceListener?.let { runCatching { context.getSystemService(InputManager::class.java).unregisterInputDeviceListener(it) } }
        deviceListener = null
        sensorThread?.quitSafely()
        sensorThread = null
        holder = null
        gyroSink = null
    }
}
