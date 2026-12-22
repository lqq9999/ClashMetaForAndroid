package com.github.kr328.clash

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

                AlertDialog.Builder(this@ConnectionsActivity)
                    .setTitle("改分流规则")
                    .setMessage(
                        "$title:${connection.destinationPort}\n" +
                            "应用：${connection.appLabel.ifEmpty { "未知应用" }}\n" +
                            "当前规则：$currentRule\n" +
                            "节点链：$chain\n\n" +
                            "选一个目标策略组，之后这个${if (host.isNotEmpty()) "域名" else "IP"}都走它（永久保存）。"
                    )
                    .setItems(targets.toTypedArray()) { _, which ->
                        applyManualRule(connection, targets[which])
                    }
                    .setNegativeButton("取消", null)
                    .show()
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

                AlertDialog.Builder(this@ConnectionsActivity)
                    .setTitle("手动规则（点一条删除）")
                    .setItems(rules.toTypedArray()) { _, which ->
                        confirmDeleteManualRule(rules[which])
                    }
                    .setNegativeButton("关闭", null)
                    .show()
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
