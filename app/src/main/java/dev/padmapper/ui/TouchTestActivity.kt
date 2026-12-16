package dev.padmapper.ui

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.padmapper.inject.InjectorClient
import dev.padmapper.inject.PointerState
import dev.padmapper.inject.TouchBatch
import dev.padmapper.util.DiagLog

/**
 * Build step 1: inject a tap, a swipe, and two simultaneous pointers into this screen and show
 * what actually arrives. Results ("received N events, max M pointers") go to the diagnostics log.
 */
class TouchTestActivity : Activity() {

    private lateinit var surface: TouchSurface
    private lateinit var status: TextView
    @Volatile private var testName: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        surface = TouchSurface(this)
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            text = "Injector: ${InjectorClient.status}. Touch the screen or run an injection test."
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(plainButton("Tap") { runTest("tap") })
            addView(plainButton("Swipe") { runTest("swipe") })
            addView(plainButton("Two pointers") { runTest("two") })
            addView(plainButton("Clear") { surface.clear() })
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar)
            addView(status)
        }
        setContentView(FrameLayout(this).apply {
            addView(surface)
            addView(column, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        })
    }

    private fun runTest(name: String) {
        if (InjectorClient.service == null) {
            status.text = "Injector not ready (${InjectorClient.status}). Connect Shizuku on the main screen first."
            return
        }
        surface.clear()
        testName = name
        val w = surface.width.toFloat()
        val h = surface.height.toFloat()
        // The surface fills the screen, so view coordinates == display coordinates here.
        val loc = IntArray(2).also { surface.getLocationOnScreen(it) }
        val ox = loc[0].toFloat()
        val oy = loc[1].toFloat()
        Thread {
            val ps = PointerState()
            val batch = TouchBatch()
            fun frame(block: (PointerState) -> Unit) {
                ps.beginFrame()
                block(ps)
                batch.clear()
                ps.endFrame(SystemClock.uptimeMillis(), batch)
                InjectorClient.inject(batch)
                Thread.sleep(16)
            }
            Thread.sleep(150)
            val cx = ox + w * 0.5f
            val cy = oy + h * 0.6f
            when (name) {
                "tap" -> {
                    repeat(4) { frame { it.touch(0, cx, cy) } }
                    frame { }
                }
                "swipe" -> {
                    for (i in 0..30) frame { it.touch(0, ox + w * (0.2f + 0.6f * i / 30f), cy) }
                    frame { }
                }
                "two" -> {
                    frame { it.touch(0, ox + w * 0.3f, cy) }
                    for (i in 0..30) frame {
                        it.touch(0, ox + w * 0.3f, cy - h * 0.3f * i / 30f)
                        it.touch(1, ox + w * 0.7f, cy - h * 0.3f * i / 30f)
                    }
                    frame { it.touch(1, ox + w * 0.7f, cy - h * 0.3f) }
                    frame { }
                }
            }
            Thread.sleep(150)
            runOnUiThread { report(name) }
        }.start()
    }

    private fun report(name: String) {
        val r = surface.stats
        val ok = when (name) {
            "tap" -> r.downs >= 1 && r.ups >= 1
            "swipe" -> r.downs >= 1 && r.moves >= 10 && r.ups >= 1
            else -> r.maxPointers >= 2 && r.pointerDowns >= 1 && r.pointerUps >= 1
        }
        val msg = "Touch test '$name' ${if (ok) "OK" else "FAILED"} via ${InjectorClient.injectionPath}: " +
            "down=${r.downs} pointerDown=${r.pointerDowns} move=${r.moves} pointerUp=${r.pointerUps} up=${r.ups} maxPointers=${r.maxPointers}"
        if (ok) DiagLog.i(msg) else DiagLog.e(msg)
        status.text = msg
        testName = null
    }

    class Stats {
        var downs = 0; var pointerDowns = 0; var moves = 0; var pointerUps = 0; var ups = 0; var maxPointers = 0
    }

    private class TouchSurface(context: Context) : View(context) {
        val stats = Stats()
        private val trails = HashMap<Int, MutableList<Pair<Float, Float>>>()
        private val active = HashMap<Int, Pair<Float, Float>>()
        private val colors = intArrayOf(Color.CYAN, Color.MAGENTA, Color.YELLOW, Color.GREEN, Color.RED)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 4f; textSize = 36f }

        init {
            setBackgroundColor(Color.rgb(20, 20, 28))
        }

        fun clear() {
            trails.clear(); active.clear()
            stats.downs = 0; stats.pointerDowns = 0; stats.moves = 0; stats.pointerUps = 0; stats.ups = 0; stats.maxPointers = 0
            invalidate()
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> stats.downs++
                MotionEvent.ACTION_POINTER_DOWN -> stats.pointerDowns++
                MotionEvent.ACTION_MOVE -> stats.moves++
                MotionEvent.ACTION_POINTER_UP -> stats.pointerUps++
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> stats.ups++
            }
            stats.maxPointers = maxOf(stats.maxPointers, e.pointerCount)
            for (i in 0 until e.pointerCount) {
                val id = e.getPointerId(i)
                val p = e.getX(i) to e.getY(i)
                trails.getOrPut(id) { mutableListOf() }.add(p)
                active[id] = p
            }
            when (e.actionMasked) {
                MotionEvent.ACTION_POINTER_UP -> active.remove(e.getPointerId(e.actionIndex))
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> active.clear()
            }
            invalidate()
            return true
        }

        override fun onDraw(c: Canvas) {
            for ((id, pts) in trails) {
                paint.color = colors[id % colors.size]
                for (k in 1 until pts.size) c.drawLine(pts[k - 1].first, pts[k - 1].second, pts[k].first, pts[k].second, paint)
            }
            for ((id, p) in active) {
                paint.color = colors[id % colors.size]
                c.drawCircle(p.first, p.second, 40f, paint)
                c.drawText("id $id", p.first + 48f, p.second, paint)
            }
            paint.color = Color.WHITE
            c.drawText(
                "down ${stats.downs}  ptrDown ${stats.pointerDowns}  move ${stats.moves}  ptrUp ${stats.pointerUps}  up ${stats.ups}  max ${stats.maxPointers}",
                24f, height - 40f, paint,
            )
        }
    }
}
