package com.github.kr328.clash.design

import android.content.Context
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import com.github.kr328.clash.design.store.UiStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class WebDavBackupDesign(context: Context) : Design<WebDavBackupDesign.Request>(context) {
    enum class Request {
        Test, Backup, Restore, IntervalChanged,
    }

    private val store = UiStore(context)
    private val density = context.resources.displayMetrics.density

    private fun dp(value: Int): Int = (value * density).toInt()

    private val urlInput = EditText(context).apply {
        hint = "服务器地址，如 https://dav.jianguoyun.com/dav/"
        setText(store.webdavUrl)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        setSingleLine(true)
    }
    private val usernameInput = EditText(context).apply {
        hint = "账号（坚果云填邮箱）"
        setText(store.webdavUsername)
        setSingleLine(true)
    }
    private val passwordInput = EditText(context).apply {
        hint = "应用密码（坚果云第三方应用密码，不是登录密码）"
        setText(store.webdavPassword)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        setSingleLine(true)
    }
    private val folderInput = EditText(context).apply {
        hint = "远程文件夹"
        setText(store.webdavFolder)
        setSingleLine(true)
    }
    private val statusView = TextView(context).apply {
        textSize = 14f
    }
    private val intervalGroup = RadioGroup(context).apply {
        orientation = RadioGroup.HORIZONTAL
    }
    private val intervalButtons = listOf(
        RadioButton(context).apply { text = "关"; id = View.generateViewId() },
        RadioButton(context).apply { text = "每天"; id = View.generateViewId() },
        RadioButton(context).apply { text = "每周"; id = View.generateViewId() },
    )
    private val actionButtons = mutableListOf<Button>()

    override val root: View = ScrollView(context).apply {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(76), dp(20), dp(24))

            addView(TextView(context).apply {
                text = "WebDAV 备份"
                textSize = 22f
            })
            addView(TextView(context).apply {
                text = "备份订阅和设置到坚果云等 WebDAV。密码只存在本机，不会打进备份包。恢复会覆盖当前订阅和设置，完成后自动重启 App。"
                textSize = 13f
                setPadding(0, dp(8), 0, dp(16))
            })

            fun label(text: String) = TextView(context).apply {
                this.text = text
                textSize = 13f
                setPadding(0, dp(10), 0, 0)
            }

            addView(label("服务器地址"))
            addView(urlInput)
            addView(label("账号"))
            addView(usernameInput)
            addView(label("应用密码"))
            addView(passwordInput)
            addView(label("远程文件夹"))
            addView(folderInput)

            addView(label("自动备份"))
            intervalButtons.forEach { intervalGroup.addView(it) }
            addView(intervalGroup)

            fun action(text: String, request: Request) = Button(context).apply {
                this.text = text
                setOnClickListener { requests.trySend(request) }
                actionButtons.add(this)
            }

            addView(action("测试连接", Request.Test))
            addView(action("立即备份", Request.Backup))
            addView(action("从 WebDAV 恢复", Request.Restore))

            addView(statusView.apply { setPadding(0, dp(16), 0, 0) })
        }
        addView(column)
    }

    init {
        val checked = when (store.webdavAutoIntervalDays) {
            1 -> 1
            7 -> 2
            else -> 0
        }
        intervalGroup.check(intervalButtons[checked].id)
        intervalGroup.setOnCheckedChangeListener { _, _ ->
            requests.trySend(Request.IntervalChanged)
        }
        refreshStatus()
    }

    /** Persist the form into UiStore; returns the interval days. */
    fun saveConfig(): Int {
        store.webdavUrl = urlInput.text.toString().trim()
        store.webdavUsername = usernameInput.text.toString().trim()
        store.webdavPassword = passwordInput.text.toString()
        store.webdavFolder = folderInput.text.toString().trim().ifEmpty { "cmfa-backup" }
        val days = when (intervalGroup.checkedRadioButtonId) {
            intervalButtons[1].id -> 1
            intervalButtons[2].id -> 7
            else -> 0
        }
        store.webdavAutoIntervalDays = days
        return days
    }

    fun setBusy(busy: Boolean, message: String? = null) {
        actionButtons.forEach { it.isEnabled = !busy }
        if (message != null) statusView.text = message
    }

    fun refreshStatus() {
        val last = store.webdavLastBackupAt
        val time = if (last > 0) {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(last))
        } else {
            "从未备份"
        }
        val result = store.webdavLastBackupResult
        statusView.text = if (result.isEmpty()) {
            "上次备份：$time"
        } else {
            "上次备份：$time\n$result"
        }
    }

    fun setStatus(message: String) {
        statusView.text = message
    }
}
