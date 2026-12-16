package dev.padmapper.service

import android.os.Process
import android.os.SystemClock
import dev.padmapper.input.ControllerState
import dev.padmapper.input.ControllerStateHolder
import dev.padmapper.inject.InjectorClient
import dev.padmapper.inject.PointerState
import dev.padmapper.inject.TouchBatch
import dev.padmapper.mapping.GyroProcessor
import dev.padmapper.mapping.MappingConfig
import dev.padmapper.mapping.ZoneMapper
import dev.padmapper.util.DiagLog
import java.util.concurrent.locks.LockSupport

/**
 * The frame loop: at frameRateHz, read the controller snapshot, let [ZoneMapper] place fingers,
 * diff them with [PointerState] and send ONE binder call with the resulting MotionEvents
 * (ups, downs, then a single MOVE carrying every active pointer).
 */
class MapperEngine(
    private val holder: ControllerStateHolder,
    val gyro: GyroProcessor,
) {
    @Volatile private var running = false
    @Volatile private var pendingConfig: MappingConfig? = null

    /**
     * While true (the layout editor is open) every finger is lifted and nothing is injected, so
     * pressing controller buttons to bind them never touches the game.
     */
    @Volatile var paused = false
    private var thread: Thread? = null

    @Volatile var framesSent = 0L
        private set
    @Volatile var lastFrameCostUs = 0L
        private set

    fun start(config: MappingConfig) {
        stop()
        gyro.configure(config.gyro)
        pendingConfig = null
        running = true
        thread = Thread({ loop(config) }, "mapper-frame").also { it.start() }
    }

    /** Apply a new (re-scaled) profile at the next frame boundary. */
    fun updateConfig(config: MappingConfig) {
        pendingConfig = config
    }

    fun stop() {
        running = false
        thread?.let {
            it.interrupt()
            it.join(500)
        }
        thread = null
    }

    private fun loop(initial: MappingConfig) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        var cfg = initial
        val mapper = ZoneMapper(cfg, gyro)
        val pointers = PointerState()
        val batch = TouchBatch()
        val state = ControllerState()
        var periodNs = 1_000_000_000L / cfg.frameRateHz
        var next = System.nanoTime()
        var lastMs = SystemClock.uptimeMillis()
        var injectorWasReady = InjectorClient.service != null
        var wasPaused = false
        DiagLog.i("Mapper started: profile '${cfg.name}' at ${cfg.frameRateHz} Hz")

        try {
            while (running) {
                val t0 = System.nanoTime()
                val now = SystemClock.uptimeMillis()
                val dt = ((now - lastMs) / 1000f).coerceIn(0f, 0.1f)
                lastMs = now

                pendingConfig?.let { c ->
                    pendingConfig = null
                    batch.clear()
                    pointers.releaseAll(now, batch)
                    InjectorClient.inject(batch)
                    cfg = c
                    mapper.setConfig(c)
                    gyro.configure(c.gyro)
                    periodNs = 1_000_000_000L / c.frameRateHz
                }

                val ready = InjectorClient.service != null
                if (ready && !injectorWasReady) {
                    // Injector (re)connected: anything we thought was on screen is gone.
                    pointers.reset()
                    mapper.reset()
                }
                injectorWasReady = ready

                val isPaused = paused
                if (isPaused != wasPaused) {
                    wasPaused = isPaused
                    if (!isPaused) mapper.reset() // start clean: no half-held buttons or stale gyro
                }

                holder.read(state)
                pointers.beginFrame() // with no touch() calls this frame, endFrame lifts every finger
                if (ready && state.connected && !isPaused) mapper.frame(state, now, dt, pointers)
                batch.clear()
                pointers.endFrame(now, batch)
                if (!batch.isEmpty && ready) {
                    if (InjectorClient.inject(batch)) framesSent++
                }
                lastFrameCostUs = (System.nanoTime() - t0) / 1000

                next += periodNs
                val sleep = next - System.nanoTime()
                if (sleep > 0) LockSupport.parkNanos(sleep) else next = System.nanoTime()
            }
        } catch (t: Throwable) {
            DiagLog.e("Mapper loop crashed", t)
        } finally {
            batch.clear()
            pointers.releaseAll(SystemClock.uptimeMillis(), batch)
            InjectorClient.inject(batch)
            DiagLog.i("Mapper stopped")
        }
    }
}
