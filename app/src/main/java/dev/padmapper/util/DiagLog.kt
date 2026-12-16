package dev.padmapper.util

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Small diagnostics log: which injection path / controller source worked, warnings and errors.
 * Kept in memory (ring buffer) and mirrored to filesDir/diagnostics.log (capped, app-private) and
 * logcat (tag "PadMapper"). Never log controller state, coordinates or other device state here.
 */
object DiagLog {
    private const val TAG = "PadMapper"
    private const val MAX_LINES = 400
    private const val MAX_FILE_BYTES = 128 * 1024

    enum class Level { INFO, WARN, ERROR }

    private val lines = ArrayDeque<String>()
    private val listeners = mutableSetOf<() -> Unit>()
    private var file: File? = null
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        synchronized(this) {
            if (file != null) return
            val f = File(context.filesDir, "diagnostics.log")
            file = f
            if (f.exists()) {
                runCatching { f.readLines().takeLast(MAX_LINES / 2).forEach { lines.addLast(it) } }
            }
        }
    }

    fun i(msg: String) = add(Level.INFO, msg)
    fun w(msg: String) = add(Level.WARN, msg)
    fun e(msg: String, t: Throwable? = null) =
        add(Level.ERROR, if (t != null) "$msg: ${t.javaClass.simpleName}: ${t.message?.take(200)}" else msg)

    private fun add(level: Level, msg: String) {
        when (level) {
            Level.INFO -> Log.i(TAG, msg)
            Level.WARN -> Log.w(TAG, msg)
            Level.ERROR -> Log.e(TAG, msg)
        }
        val line = "${fmt.format(Date())} ${level.name.first()} $msg"
        val snapshot: List<() -> Unit>
        synchronized(this) {
            lines.addLast(line)
            while (lines.size > MAX_LINES) lines.removeFirst()
            file?.let { f ->
                runCatching {
                    if (f.length() > MAX_FILE_BYTES) f.writeText(lines.joinToString("\n", postfix = "\n"))
                    else f.appendText(line + "\n")
                }
            }
            snapshot = listeners.toList()
        }
        snapshot.forEach { runCatching { it() } }
    }

    fun text(): String = synchronized(this) { lines.joinToString("\n") }

    fun clear() {
        synchronized(this) {
            lines.clear()
            file?.let { runCatching { it.writeText("") } }
        }
    }

    fun addListener(l: () -> Unit) = synchronized(this) { listeners += l }
    fun removeListener(l: () -> Unit) = synchronized(this) { listeners -= l }
}
