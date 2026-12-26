package com.github.kr328.clash

import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.ConnectionInfo
import com.github.kr328.clash.design.ConnectionsDesign
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

// Live connections page. Polls the kernel snapshot once a second
// while visible; tapping a connection lets the user pin its host
// (or IP) to a chosen group with a permanent manual rule stored
// in the persist override, applied on every config load.
// (v16 build trigger after Actions re-enable; no behavior change.)
class ConnectionsActivity : BaseActivity<ConnectionsDesign>() {
    override suspend fun main() {
        val design = ConnectionsDesign(this)
        setContentDesign(design)

        this@ConnectionsActivity.launch {
            while (isActive) {
                try {
                    if (!clashRunning) {
                        design.setStatus("Clash 未运行，启动后显示实时请求")
                        design.submit(emptyList())
                    } else {
                        val connections = withClash { queryConnections() }
                        design.setStatus("共 ${connections.size} 条连接 · 点一条可改分流规则")
                        design.submit(connections)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    design.setStatus("读取连接失败：${e.javaClass.simpleName}: ${e.message}")
                }

                delay(1000)
            }
        }

        while (isActive) {
            select<Unit> {
                events.onReceive { }
                design.requests.onReceive {
                    try {
                        when (it) {
                            is ConnectionsDesign.Request.Click ->
                                design.chooseTarget(it.connection)
                            is ConnectionsDesign.Request.Disconnect ->
                                design.disconnect(it.connection)
                            ConnectionsDesign.Request.ManualRules ->
                                design.showManualRules()
                            ConnectionsDesign.Request.DisconnectAll ->
                                design.disconnectAll()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        design.setStatus("操作失败：${e.javaClass.simpleName}: ${e.message}")
                    }
                }
            }
        }
    }

    private fun ConnectionsDesign.disconnect(connection: ConnectionInfo) {
        this@ConnectionsActivity.launch {
            try {
                withClash { closeConnection(connection.id) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                setStatus("断开失败：${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun ConnectionsDesign.disconnectAll() {
        this@ConnectionsActivity.launch {
            try {
                val connections = withClash { queryConnections() }

                if (connections.isEmpty()) {
                    setStatus("没有可断开的连接")
                    return@launch
                }

                AlertDialog.Builder(this@ConnectionsActivity)
                    .setTitle("断开全部连接？")
                    .setMessage(
                        "将断开当前 ${connections.size} 条连接，" +
                            "应用会自动重连（走当前规则）。"
                    )
                    .setPositiveButton("断开全部") { _, _ ->
                        this@ConnectionsActivity.launch {
                            try {
                                val current = withClash { queryConnections() }
                                var closed = 0

                                for (connection in current) {
                                    if (withClash {
                                            closeConnection(connection.id)
                                        }
                                    ) {
                                        closed++
                                    }
                                }

                                setStatus("已断开 $closed 条连接")
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                setStatus(
                                    "断开失败：${e.javaClass.simpleName}: ${e.message}"
                                )
                            }
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                setStatus("读取连接失败：${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun ConnectionsDesign.chooseTarget(connection: ConnectionInfo) {
        this@ConnectionsActivity.launch {
            try {
                val groups = withClash { queryProxyGroupNames(false) }
                val targets = (groups + listOf("DIRECT", "REJECT")).distinct()

                val host = connection.host
                val title = if (host.isNotEmpty()) host else connection.destinationIP
                val currentRule = if (connection.rulePayload.isEmpty()) {
                    connection.rule
                } else {
                    "${connection.rule},${connection.rulePayload}"
                }
                val chain = connection.chains.joinToString(" → ")

                // Custom view, not setMessage + setItems: AlertDialog
                // shows the message instead of the item list, so the
                // groups were invisible on device.
                showChoiceDialog(
                    title = "改分流规则",
                    info = "$title:${connection.destinationPort}\n" +
                        "应用：${connection.appLabel.ifEmpty { "未知应用" }}\n" +
                        "当前规则：$currentRule\n" +
                        "节点链：$chain\n\n" +
                        "选一个目标策略组，之后这个${if (host.isNotEmpty()) "域名" else "IP"}都走它（永久保存）。",
                    items = targets,
                    negativeText = "取消",
                ) { which ->
                    applyManualRule(connection, targets[which])
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                setStatus("读取策略组失败：${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun ConnectionsDesign.applyManualRule(connection: ConnectionInfo, target: String) {
        this@ConnectionsActivity.launch {
            try {
                val rule = manualRuleFor(connection, target)
                val key = manualRuleKey(rule)

                withClash {
                    val override = queryOverride(Clash.OverrideSlot.Persist)
                    val rules = (override.app.manualRules ?: emptyList())
                        .filterNot { manualRuleKey(it) == key }
                    override.app.manualRules = rules + rule
                    patchOverride(Clash.OverrideSlot.Persist, override)
                }

                // patchOverride broadcasts override-changed and the
                // service reloads the config; give it a beat, then
                // close existing connections to this host so the
                // next one re-matches with the new rule.
                delay(800)
                withClash {
                    closeConnectionsByHost(connection.host, connection.destinationIP)
                }

                setStatus("已保存规则：$rule（配置已重载）")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                setStatus("保存规则失败：${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun ConnectionsDesign.showManualRules() {
        this@ConnectionsActivity.launch {
            try {
                val rules = withClash {
                    queryOverride(Clash.OverrideSlot.Persist).app.manualRules ?: emptyList()
                }

                if (rules.isEmpty()) {
                    AlertDialog.Builder(this@ConnectionsActivity)
                        .setTitle("手动规则")
                        .setMessage("还没有手动规则。点一条连接就可以给它的域名或 IP 指定策略组。")
                        .setPositiveButton("好", null)
                        .show()
                    return@launch
                }

                showChoiceDialog(
                    title = "手动规则（点一条删除）",
                    info = null,
                    items = rules,
                    negativeText = "关闭",
                ) { which ->
                    confirmDeleteManualRule(rules[which])
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                setStatus("读取手动规则失败：${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun ConnectionsDesign.confirmDeleteManualRule(rule: String) {
        AlertDialog.Builder(this@ConnectionsActivity)
            .setTitle("删除这条规则？")
            .setMessage(rule)
            .setPositiveButton("删除") { _, _ ->
                this@ConnectionsActivity.launch {
                    try {
                        withClash {
                            val override = queryOverride(Clash.OverrideSlot.Persist)
                            override.app.manualRules =
                                (override.app.manualRules ?: emptyList()).filterNot { it == rule }
                            patchOverride(Clash.OverrideSlot.Persist, override)
                        }

                        delay(800)
                        withClash {
                            val parts = rule.split(",")
                            if (parts.size >= 3) {
                                when (parts[0]) {
                                    "DOMAIN-SUFFIX" -> closeConnectionsByHost(parts[1], "")
                                    "IP-CIDR" -> closeConnectionsByHost(
                                        "",
                                        parts[1].substringBefore("/")
                                    )
                                }
                            }
                        }

                        setStatus("已删除规则：$rule（配置已重载）")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        setStatus("删除规则失败：${e.javaClass.simpleName}: ${e.message}")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // Info text on top, scrollable large-button list below; tapping
    // an item dismisses and reports its index.
    private fun showChoiceDialog(
        title: String,
        info: String?,
        items: List<String>,
        negativeText: String,
        onPick: (Int) -> Unit,
    ) {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(8))
        }

        if (info != null) {
            layout.addView(TextView(this).apply {
                text = info
                textSize = 15f
                setPadding(0, 0, 0, dp(16))
            })
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(layout) })
            .setNegativeButton(negativeText, null)
            .create()

        items.forEachIndexed { index, item ->
            layout.addView(Button(this).apply {
                text = item
                textSize = 16f
                isAllCaps = false
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                minHeight = dp(52)
                setPadding(dp(16), dp(8), dp(16), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) }
                setOnClickListener {
                    dialog.dismiss()
                    onPick(index)
                }
            })
        }

        dialog.show()
    }

    companion object {
        fun manualRuleFor(connection: ConnectionInfo, target: String): String {
            return if (connection.host.isNotEmpty()) {
                "DOMAIN-SUFFIX,${connection.host},$target"
            } else if (connection.destinationIP.contains(":")) {
                "IP-CIDR,${connection.destinationIP}/128,$target,no-resolve"
            } else {
                "IP-CIDR,${connection.destinationIP}/32,$target,no-resolve"
            }
        }

        // Identity of a manual rule ignoring its target, so picking
        // a new group for the same host updates instead of stacking.
        fun manualRuleKey(rule: String): String {
            val parts = rule.split(",")
            return if (parts.size >= 2) "${parts[0]},${parts[1]}" else rule
        }
    }
}
