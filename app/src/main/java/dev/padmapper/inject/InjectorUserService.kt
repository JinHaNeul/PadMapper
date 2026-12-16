package dev.padmapper.inject

import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import java.lang.reflect.Method
import kotlin.system.exitProcess

/**
 * Shizuku UserService: runs in its own process started by the Shizuku server, with the shell uid
 * (adb-started Shizuku) or root. It is NOT an Android Service component and is not declared in the
 * manifest; only Shizuku can start it, and only our app (holding the Shizuku permission) can bind.
 *
 * Security scope, enforced here rather than trusted to the caller:
 *  - The only privileged operation is InputManager.injectInputEvent() of touchscreen MotionEvents.
 *  - Actions are allow-listed (DOWN / UP / MOVE / CANCEL / POINTER_DOWN / POINTER_UP), at most 10
 *    pointers with ids 0..9, finite coordinates in a sane range, source forced to SOURCE_TOUCHSCREEN.
 *  - It logs nothing about the events or device state: only the resolved injection path and
 *    exception class names on failure.
 */
class InjectorUserService : IInjectorService.Stub() {

    private companion object {
        const val TAG = "PadMapper.Injector"
        const val INJECT_MODE_ASYNC = 0 // InputManager.INJECT_INPUT_EVENT_MODE_ASYNC
        const val MAX_EVENTS_PER_BATCH = 64
        const val MAX_COORD = 16384f

        const val ERR_INVALID = -1
        const val ERR_NO_PATH = -2
        const val ERR_INJECT = -3
    }

    private fun interface Injector {
        fun inject(event: InputEvent): Boolean
    }

    @Volatile private var injector: Injector? = null
    @Volatile private var pathName: String = "unresolved"
    @Volatile private var lastErrorText: String = ""

    // Reused per call (binder calls from our single frame thread are effectively serialized).
    private val props = Array(PointerState.MAX_POINTERS) { MotionEvent.PointerProperties() }
    private val pcoords = Array(PointerState.MAX_POINTERS) { MotionEvent.PointerCoords() }

    init {
        // app_process normally runs without hidden-API enforcement, but be safe on OEM builds.
        runCatching { org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("L") }
    }

    override fun destroy() {
        exitProcess(0)
    }

    override fun exit() {
        destroy()
    }

    override fun probe(): String {
        resolve()
        return if (injector != null) pathName else "error: $lastErrorText"
    }

    override fun lastError(): String = lastErrorText

    override fun injectBatch(
        actions: IntArray?,
        pointerCounts: IntArray?,
        pointerIds: IntArray?,
        coords: FloatArray?,
        downTimes: LongArray?,
    ): Int {
        if (actions == null || pointerCounts == null || pointerIds == null || coords == null || downTimes == null) {
            return fail(ERR_INVALID, "null array")
        }
        val n = actions.size
        if (n == 0) return 0
        if (n > MAX_EVENTS_PER_BATCH || pointerCounts.size != n || downTimes.size != n ||
            coords.size != pointerIds.size * 2
        ) return fail(ERR_INVALID, "bad batch shape")

        val inj = injector ?: run { resolve(); injector } ?: return ERR_NO_PATH

        var p = 0
        val now = SystemClock.uptimeMillis()
        for (e in 0 until n) {
            val count = pointerCounts[e]
            if (count < 1 || count > PointerState.MAX_POINTERS || p + count > pointerIds.size) {
                return fail(ERR_INVALID, "bad pointer count")
            }
            val action = actions[e]
            if (!isAllowedAction(action, count)) return fail(ERR_INVALID, "action not allowed")
            for (i in 0 until count) {
                val id = pointerIds[p + i]
                val x = coords[(p + i) * 2]
                val y = coords[(p + i) * 2 + 1]
                if (id !in 0 until PointerState.MAX_POINTERS || !x.isFinite() || !y.isFinite() ||
                    x < 0f || y < 0f || x > MAX_COORD || y > MAX_COORD
                ) return fail(ERR_INVALID, "bad pointer")
                props[i].clear()
                props[i].id = id
                props[i].toolType = MotionEvent.TOOL_TYPE_FINGER
                pcoords[i].clear()
                pcoords[i].x = x
                pcoords[i].y = y
                pcoords[i].pressure = 1f
                pcoords[i].size = 0.05f
                pcoords[i].touchMajor = 12f
                pcoords[i].touchMinor = 12f
            }
            p += count

            val downTime = downTimes[e].coerceIn(0L, now)
            val ev = MotionEvent.obtain(
                downTime, now, action, count, props, pcoords,
                /* metaState */ 0, /* buttonState */ 0, /* xPrecision */ 1f, /* yPrecision */ 1f,
                /* deviceId */ 0, /* edgeFlags */ 0, InputDevice.SOURCE_TOUCHSCREEN, /* flags */ 0,
            )
            try {
                if (!inj.inject(ev)) return fail(ERR_INJECT, "injectInputEvent returned false")
            } catch (t: Throwable) {
                return fail(ERR_INJECT, describe(t))
            } finally {
                ev.recycle()
            }
        }
        return n
    }

    private fun isAllowedAction(action: Int, count: Int): Boolean {
        val masked = action and MotionEvent.ACTION_MASK
        val index = (action and MotionEvent.ACTION_POINTER_INDEX_MASK) shr MotionEvent.ACTION_POINTER_INDEX_SHIFT
        return when (masked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP -> index == 0 && count == 1
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_CANCEL -> index == 0
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> count >= 2 && index < count
            else -> false
        }
    }

    private fun fail(code: Int, msg: String): Int {
        lastErrorText = msg
        Log.e(TAG, "inject failed ($code): $msg")
        return code
    }

    @Synchronized
    private fun resolve() {
        if (injector != null) return
        val errors = ArrayList<String>()

        // Android 14+ (API 34+): InputManagerGlobal.getInstance().injectInputEvent(event, mode)
        try {
            val cls = Class.forName("android.hardware.input.InputManagerGlobal")
            val instance = cls.getMethod("getInstance").invoke(null)
            val m = cls.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            install("InputManagerGlobal", instance, m)
            return
        } catch (t: Throwable) {
            errors += "InputManagerGlobal: ${describe(t)}"
        }

        // Android <= 13 style (and some OEM builds): InputManager.getInstance().injectInputEvent(...)
        try {
            val cls = Class.forName("android.hardware.input.InputManager")
            val instance = cls.getDeclaredMethod("getInstance").apply { isAccessible = true }.invoke(null)
            val m = cls.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            install("InputManager", instance, m)
            return
        } catch (t: Throwable) {
            errors += "InputManager: ${describe(t)}"
        }

        // Last resort: the "input" system service binder directly.
        try {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "input") as IBinder
            val stub = Class.forName("android.hardware.input.IInputManager\$Stub")
            val iim = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            val m = iim.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            install("IInputManager", iim, m)
            return
        } catch (t: Throwable) {
            errors += "IInputManager: ${describe(t)}"
        }

        lastErrorText = errors.joinToString("; ")
        Log.e(TAG, "no injection path: $lastErrorText")
    }

    private fun install(name: String, target: Any, method: Method) {
        injector = Injector { ev -> method.invoke(target, ev, INJECT_MODE_ASYNC) as Boolean }
        pathName = name
        Log.i(TAG, "injection path: $name (sdk ${Build.VERSION.SDK_INT})")
    }

    private fun describe(t: Throwable): String {
        val root = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        return root.javaClass.simpleName + (root.message?.let { ": " + it.take(160) } ?: "")
    }
}
