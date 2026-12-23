package com.github.kr328.clash.design

import android.content.Context
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

// Built-in Tailscale settings: join the tailnet from inside CMFA
// (pure outbound, no second VPN app). Values live in the persist
// override; the Go config processor injects the tailscale
// outbound and the 100.64.0.0/10 + ts.net rules on every load.
class TailscaleDesign(
    context: Context,
    enable: Boolean,
    hostname: String,
    authKey: String,
    exitNode: String,
) : Design<TailscaleDesign.Request>(context) {
    enum class Request {
        Save,
    }

    data class Values(
        val enable: Boolean,
        val hostname: String,
        val authKey: String,
        val exitNode: String,
    )

    private val density = context.resources.displayMetrics.density

    private fun dp(value: Int): Int = (value * density).toInt()

    private val enableSwitch = Switch(context).apply {
        text = "启用 Tailscale"
        textSize = 16f
        isChecked = enable
        setPadding(0, dp(8), 0, dp(8))
    }
    private val hostnameInput = EditText(context).apply {
        hint = "设备名，如 cmfa-android"
        setText(hostname)
        setSingleLine(true)
    }
    private val authKeyInput = EditText(context).apply {
        hint = "auth key（在 Tailscale 后台生成）"
        setText(authKey)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        setSingleLine(true)
    }
    private val exitNodeInput = EditText(context).apply {
        hint = "exit node（可选，填设备名或 100.x 地址，空=不用）"
        setText(exitNode)
        setSingleLine(true)
    }
    private val statusView = TextView(context).apply {
        textSize = 14f
    }
    private val saveButton = Button(context).apply {
        text = "保存并应用"
        setOnClickListener { requests.trySend(Request.Save) }
    }

    override val root: View = ScrollView(context).apply {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(76), dp(20), dp(24))

            addView(TextView(context).apply {
                text = "Tailscale"
                textSize = 22f
            })
            addView(TextView(context).apply {
                text = "直接在 CMFA 里加入你的 tailnet，访问群晖等 100.x 设备，" +
                    "不用再单独开 Tailscale App。100.64.0.0/10 和 ts.net 域名会自动走 Tailscale。" +
                    "auth key 只存在本机，WebDAV 备份不会带上它。"
                textSize = 13f
                setPadding(0, dp(8), 0, dp(16))
            })

            fun label(text: String) = TextView(context).apply {
                this.text = text
                textSize = 13f
                setPadding(0, dp(10), 0, 0)
            }

            addView(enableSwitch)
            addView(label("设备名"))
            addView(hostnameInput)
            addView(label("auth key"))
            addView(authKeyInput)
            addView(label("exit node"))
            addView(exitNodeInput)
            addView(saveButton)
            addView(statusView.apply { setPadding(0, dp(16), 0, 0) })
        }
        addView(column)
    }

    fun values(): Values = Values(
        enable = enableSwitch.isChecked,
        hostname = hostnameInput.text.toString().trim()
            .ifEmpty { "cmfa-android" },
        authKey = authKeyInput.text.toString().trim(),
        exitNode = exitNodeInput.text.toString().trim(),
    )

    fun setBusy(busy: Boolean, message: String? = null) {
        saveButton.isEnabled = !busy
        if (message != null) statusView.text = message
    }

    fun setStatus(message: String) {
        statusView.text = message
    }
}
