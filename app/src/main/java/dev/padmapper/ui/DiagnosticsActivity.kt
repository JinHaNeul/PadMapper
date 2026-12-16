package dev.padmapper.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.padmapper.BuildConfig
import dev.padmapper.input.Button
import dev.padmapper.input.ControllerState
import dev.padmapper.inject.InjectorClient
import dev.padmapper.service.MapperForegroundService
import dev.padmapper.util.DiagLog

/**
 * Shows the diagnostics log (injection path, source selection, warnings, errors) with a copy
 * button, plus a live readout of controller input that is displayed but never logged.
 */
class DiagnosticsActivity : Activity() {

    private lateinit var live: TextView
    private lateinit var log: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val state = ControllerState()
    private val logListener: () -> Unit = { runOnUiThread { log.text = DiagLog.text() } }

    private val ticker = object : Runnable {
        override fun run() {
            updateLive()
            handler.postDelayed(this, 100)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagLog.init(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(24))
        }
        setContentView(ScrollView(this).apply { addView(root) })
        root.header("Live input (not logged)")
        live = root.label(mono = true)
        root.row(
            plainButton("Copy log") { copy() },
            plainButton("Clear log") { DiagLog.clear(); log.text = "" },
        )
        root.header("Log")
        log = root.label(DiagLog.text(), mono = true).also { it.textSize = 11f }
    }

    override fun onResume() {
        super.onResume()
        DiagLog.addListener(logListener)
        log.text = DiagLog.text()
        handler.post(ticker)
    }

    override fun onPause() {
        DiagLog.removeListener(logListener)
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun updateLive() {
        MapperForegroundService.stateHolder.read(state)
        val pressed = Button.entries.filter { state.pressed(it) }.joinToString(" ") { it.name }
        val e = MapperForegroundService.engine
        live.text = buildString {
            append("mapper: ").append(if (MapperForegroundService.running) "running" else "stopped").append('\n')
            append("injector: ").append(InjectorClient.status).append(" / ").append(InjectorClient.injectionPath).append('\n')
            append("connected: ").append(state.connected).append("  gyro: ").append(state.hasGyro).append('\n')
            append("L(%+.2f, %+.2f)  R(%+.2f, %+.2f)  L2 %.2f  R2 %.2f\n".format(state.lx, state.ly, state.rx, state.ry, state.l2, state.r2))
            append("gyro deg/s  pitch %+7.1f  yaw %+7.1f  roll %+7.1f\n".format(state.gyroPitch, state.gyroYaw, state.gyroRoll))
            append("buttons: ").append(pressed.ifEmpty { "-" }).append('\n')
            if (e != null) append("frames sent: ${e.framesSent}  frame cost: ${e.lastFrameCostUs} us")
        }
    }

    private fun copy() {
        val header = "PadMapper ${BuildConfig.VERSION_NAME} · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n" +
            "Injector: ${InjectorClient.status} / ${InjectorClient.injectionPath}\n\n"
        getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("PadMapper diagnostics", header + DiagLog.text()))
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    }
}
