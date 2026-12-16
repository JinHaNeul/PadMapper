package dev.padmapper.ui

import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Tiny helpers to build simple screens in code (no extra UI libraries). */
internal fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

internal fun LinearLayout.header(text: String): TextView = TextView(context).also {
    it.text = text
    it.textSize = 18f
    it.setTypeface(it.typeface, Typeface.BOLD)
    it.setPadding(0, context.dp(16), 0, context.dp(4))
    addView(it)
}

internal fun LinearLayout.label(text: String = "", mono: Boolean = false): TextView = TextView(context).also {
    it.text = text
    it.textSize = 14f
    if (mono) it.typeface = Typeface.MONOSPACE
    it.setTextIsSelectable(true)
    addView(it)
}

internal fun LinearLayout.button(text: String, onClick: () -> Unit): Button = Button(context).also {
    it.text = text
    it.isAllCaps = false
    it.setOnClickListener { onClick() }
    addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
}

internal fun LinearLayout.row(vararg views: View) {
    val r = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    views.forEach { r.addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
    addView(r)
}

internal fun Context.plainButton(text: String, onClick: () -> Unit): Button = Button(this).also {
    it.text = text
    it.isAllCaps = false
    it.setOnClickListener { onClick() }
}
