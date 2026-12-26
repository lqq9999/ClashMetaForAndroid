package com.github.kr328.clash.util

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.github.kr328.clash.design.Design

// Programmatic simple page in the style of TailscaleDesign /
// WebDavBackupDesign: title, explanation, status line, a fixed
// controls area (search, action buttons) and a content area the
// activity rebuilds as data changes. Used by the extra-node
// pages, whose lists are dynamic enough that the activity builds
// the rows itself.
class SimplePageDesign(
    context: Context,
    title: String,
    subtitle: String,
) : Design<Unit>(context) {
    private val density = context.resources.displayMetrics.density

    fun dp(value: Int): Int = (value * density).toInt()

    val statusView = TextView(context).apply {
        textSize = 14f
        setPadding(0, dp(8), 0, dp(8))
    }

    val controls = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }

    val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }

    override val root: View = ScrollView(context).apply {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(76), dp(20), dp(32))

            addView(TextView(context).apply {
                text = title
                textSize = 22f
            })
            addView(TextView(context).apply {
                text = subtitle
                textSize = 13f
                setPadding(0, dp(8), 0, 0)
            })
            addView(statusView)
            addView(controls)
            addView(content)
        }
        addView(column)
    }

    fun setStatus(message: String) {
        statusView.text = message
    }
}

// Small view factories shared by the extra-node pages.
class UiBuilder(val context: Context) {
    private val density = context.resources.displayMetrics.density

    fun dp(value: Int): Int = (value * density).toInt()

    fun label(
        text: String,
        size: Float = 14f,
        bold: Boolean = false,
    ): TextView = TextView(context).apply {
        this.text = text
        textSize = size
        if (bold)
            setTypeface(typeface, Typeface.BOLD)
    }

    fun button(text: String, onClick: () -> Unit): Button =
        Button(context).apply {
            this.text = text
            textSize = 14f
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(12), dp(4), dp(12), dp(4))
            setOnClickListener { onClick() }
        }

    fun row(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    fun column(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }

    // Weight-1 layout params for the flexible child of a row.
    fun weighted(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
        )

    fun spacer(heightDp: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp),
        )
    }
}
