package dev.padmapper.input

import android.content.Context
import android.hardware.usb.UsbManager
import dev.padmapper.util.DiagLog

/**
 * Picks and runs a [ControllerSource].
 *
 * AUTO order (as specified): DS4 gyro through InputDevice.getSensorManager() first; if the kernel
 * does not expose the DS4 motion sensors, fall back to raw HID parsing, which is only possible
 * over USB (UsbManager). If neither gives gyro, buttons/sticks still work through accessibility.
 */
class ControllerManager(private val context: Context) {

    enum class Mode { AUTO, SENSOR, USB_HID }

    var active: ControllerSource? = null
        private set

    fun start(mode: Mode, state: ControllerStateHolder, gyro: GyroSink): ControllerSource? {
        stop()
        val usbDs4 = context.getSystemService(UsbManager::class.java)?.let { Ds4HidSource.findDs4(it) }
        val candidates: List<ControllerSource> = when (mode) {
            Mode.SENSOR -> listOf(Ds4SensorSource(context))
            Mode.USB_HID -> listOf(Ds4HidSource(context))
            Mode.AUTO -> {
                val sensorGyro = Ds4SensorSource.gyroSensorOf(Ds4SensorSource.findDs4InputDevice()) != null
                when {
                    sensorGyro && GamepadAccessibilityService.isConnected -> listOf(Ds4SensorSource(context), Ds4HidSource(context))
                    usbDs4 != null -> {
                        DiagLog.i("Auto: no usable InputDevice gyro${if (!GamepadAccessibilityService.isConnected) " / accessibility off" else ""}; trying USB HID")
                        listOf(Ds4HidSource(context), Ds4SensorSource(context))
                    }
                    else -> {
                        if (!sensorGyro) DiagLog.w("Auto: kernel exposes no DS4 gyro sensor and no DS4 is on USB; gyro aiming unavailable (connect via USB-C OTG for gyro)")
                        listOf(Ds4SensorSource(context))
                    }
                }
            }
        }
        for (c in candidates) {
            if (c.start(state, gyro)) {
                active = c
                DiagLog.i("Controller source: ${c.id} - ${c.description} (gyro: ${if (c.providesGyro) "yes" else "no"})")
                return c
            }
        }
        DiagLog.e("No controller source could start (mode $mode)")
        return null
    }

    fun stop() {
        active?.let { runCatching { it.stop() } }
        active = null
    }
}
