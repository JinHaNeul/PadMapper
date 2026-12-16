package dev.padmapper.input

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import dev.padmapper.util.DiagLog

/**
 * Receives Bluetooth/USB gamepad buttons and sticks while the game has input focus.
 *
 * - Buttons: key-event filtering (flagRequestFilterKeyEvents).
 * - Sticks/triggers/d-pad hat: motion-event interception for SOURCE_JOYSTICK (API 34+,
 *   AccessibilityServiceInfo.setMotionEventSources).
 *
 * Events are consumed (the game does not see them) only while the mapper is running; otherwise
 * they pass through untouched and the controller behaves normally. It never reads window content.
 */
class GamepadAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: GamepadAccessibilityService? = null
            private set

        @Volatile private var target: ControllerStateHolder? = null

        val isConnected: Boolean get() = instance != null

        /** Start (holder != null) or stop (null) routing gamepad input into [holder]. */
        fun route(holder: ControllerStateHolder?) {
            target = holder
            instance?.updateInterception(holder != null)
        }

        private fun keyToButton(keyCode: Int): Button? = when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> Button.CROSS
            KeyEvent.KEYCODE_BUTTON_B -> Button.CIRCLE
            KeyEvent.KEYCODE_BUTTON_X -> Button.SQUARE
            KeyEvent.KEYCODE_BUTTON_Y -> Button.TRIANGLE
            KeyEvent.KEYCODE_BUTTON_L1 -> Button.L1
            KeyEvent.KEYCODE_BUTTON_R1 -> Button.R1
            KeyEvent.KEYCODE_BUTTON_L2 -> Button.L2
            KeyEvent.KEYCODE_BUTTON_R2 -> Button.R2
            KeyEvent.KEYCODE_BUTTON_THUMBL -> Button.L3
            KeyEvent.KEYCODE_BUTTON_THUMBR -> Button.R3
            KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BACK -> Button.SHARE
            KeyEvent.KEYCODE_BUTTON_START -> Button.OPTIONS
            KeyEvent.KEYCODE_BUTTON_MODE -> Button.PS
            KeyEvent.KEYCODE_BUTTON_1 -> Button.TOUCHPAD
            KeyEvent.KEYCODE_DPAD_UP -> Button.DPAD_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> Button.DPAD_DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> Button.DPAD_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> Button.DPAD_RIGHT
            else -> null
        }

        private fun isGamepad(device: InputDevice?, source: Int): Boolean {
            if ((source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD) return true
            if ((source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) return true
            val s = device?.sources ?: return false
            return ((s and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD) ||
                ((s and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK)
        }
    }

    // Track hat-generated dpad separately from DPAD key events so they don't fight.
    private var hatMask = 0
    private var keyMask = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        DiagLog.i("Accessibility service connected (motion interception ${if (Build.VERSION.SDK_INT >= 34) "available" else "needs Android 14+"})")
        updateInterception(target != null)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        DiagLog.w("Accessibility service disabled/unbound")
        return super.onUnbind(intent)
    }

    fun updateInterception(on: Boolean) {
        if (Build.VERSION.SDK_INT < 34) return
        runCatching {
            val info = serviceInfo ?: return
            val wanted = if (on) InputDevice.SOURCE_JOYSTICK else 0
            if (info.motionEventSources != wanted) {
                info.motionEventSources = wanted
                serviceInfo = info
            }
        }.onFailure { DiagLog.e("Could not change motion-event interception", it) }
        if (!on) {
            hatMask = 0
            keyMask = 0
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val holder = target ?: return false
        if (!isGamepad(event.device, event.source)) return false
        val button = keyToButton(event.keyCode) ?: return false
        when (event.action) {
            KeyEvent.ACTION_DOWN -> keyMask = keyMask or button.mask
            KeyEvent.ACTION_UP -> keyMask = keyMask and button.mask.inv()
            else -> return true
        }
        val combined = keyMask or hatMask
        holder.update { it.buttons = combined; it.connected = true }
        return true // consumed: the game must not also get the raw button
    }

    override fun onMotionEvent(event: MotionEvent) {
        val holder = target ?: return
        if ((event.source and InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) return
        val dev = event.device
        val useZ = dev?.getMotionRange(MotionEvent.AXIS_Z) != null
        val lx = event.getAxisValue(MotionEvent.AXIS_X)
        val ly = event.getAxisValue(MotionEvent.AXIS_Y)
        val rx = event.getAxisValue(if (useZ) MotionEvent.AXIS_Z else MotionEvent.AXIS_RX)
        val ry = event.getAxisValue(if (useZ) MotionEvent.AXIS_RZ else MotionEvent.AXIS_RY)
        val l2 = maxOf(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE))
        val r2 = maxOf(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS))
        val hx = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        var hat = 0
        if (hx < -0.5f) hat = hat or Button.DPAD_LEFT.mask
        if (hx > 0.5f) hat = hat or Button.DPAD_RIGHT.mask
        if (hy < -0.5f) hat = hat or Button.DPAD_UP.mask
        if (hy > 0.5f) hat = hat or Button.DPAD_DOWN.mask
        hatMask = hat
        val combined = keyMask or hatMask
        holder.update {
            it.lx = lx; it.ly = ly; it.rx = rx; it.ry = ry
            it.l2 = l2.coerceIn(0f, 1f); it.r2 = r2.coerceIn(0f, 1f)
            it.buttons = combined
            it.connected = true
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit
}
