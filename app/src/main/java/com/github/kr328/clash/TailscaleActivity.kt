package com.github.kr328.clash

import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.ConfigurationOverride
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.design.TailscaleDesign
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

// Tailscale settings page. Saving writes the persist override,
// which broadcasts override-changed and reloads the config, so
// the tailscale outbound appears/disappears without restarting
// the app. The auth key is entered here by the user and never
// leaves the device (WebDAV backup strips it).
class TailscaleActivity : BaseActivity<TailscaleDesign>() {
    override suspend fun main() {
        val saved = withClash {
            queryOverride(Clash.OverrideSlot.Persist).app.tailscale
        }

        val design = TailscaleDesign(
            this,
            enable = saved?.enable == true,
            hostname = saved?.hostname.orEmpty().ifEmpty { "cmfa-android" },
            authKey = saved?.authKey.orEmpty(),
            exitNode = saved?.exitNode.orEmpty(),
            acceptRoutes = saved?.acceptRoutes != false,
        )

        setContentDesign(design)
        design.refreshNodeStatus()

        while (isActive) {
            select<Unit> {
                events.onReceive { }
                design.requests.onReceive {
                    when (it) {
                        TailscaleDesign.Request.Save -> design.save()
                        TailscaleDesign.Request.Test -> design.testConnection()
                    }
                }
            }
        }
    }

    private fun TailscaleDesign.save() {
        val values = values()

        this@TailscaleActivity.launch {
            setBusy(true, "正在保存…")
            try {
                withClash {
                    val override = queryOverride(Clash.OverrideSlot.Persist)
                    override.app.tailscale = ConfigurationOverride.Tailscale(
                        enable = values.enable,
                        hostname = values.hostname,
                        authKey = values.authKey.ifEmpty { null },
                        exitNode = values.exitNode.ifEmpty { null },
                        acceptRoutes = values.acceptRoutes,
                    )
                    patchOverride(Clash.OverrideSlot.Persist, override)
                }

                // Config reload is asynchronous; give it a beat
                // before checking the injected node.
                kotlinx.coroutines.delay(800)
                refreshNodeStatus()

                setBusy(
                    false,
                    when {
                        !values.enable ->
                            "已保存，Tailscale 已关闭，配置已重载。"
                        values.authKey.isEmpty() ->
                            "已保存，但还没填 auth key，填好后再保存一次才会连接。"
                        else ->
                            "已保存，配置已重载。首次连接需要几秒，" +
                                "然后就能访问群晖等 100.x 设备了。"
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                setBusy(
                    false,
                    "保存失败：${e.javaClass.simpleName}: ${e.message}",
                )
            }
        }
    }

    // The injected outbound is named Tailscale (Tailscale-CMFA
    // when the profile already has that name). GLOBAL contains
    // every proxy, so it is where the injected node shows up.
    private suspend fun injectedNodeName(): String? {
        val group = withClash {
            queryProxyGroup("GLOBAL", ProxySort.Default)
        }

        return group.proxies.firstOrNull { proxy ->
            proxy.name == "Tailscale" ||
                proxy.name.startsWith("Tailscale-CMFA")
        }?.name
    }

    private fun TailscaleDesign.refreshNodeStatus() {
        val values = values()

        if (!values.enable || values.authKey.isEmpty()) {
            setNodeStatus(
                if (!values.enable) {
                    "状态：未启用。"
                } else {
                    "状态：已启用，但还没填 auth key，填好保存后才会注入节点。"
                }
            )
            return
        }

        this@TailscaleActivity.launch {
            try {
                val node = injectedNodeName()

                setNodeStatus(
                    if (node != null) {
                        "状态：注入节点「$node」已在当前配置里。"
                    } else {
                        "状态：当前配置里还没看到注入节点" +
                            "（Clash 没开、刚保存还没重载完，或当前订阅还没加载）。"
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                setNodeStatus(
                    "状态：读取失败：${e.javaClass.simpleName}: ${e.message}"
                )
            }
        }
    }

    // Delay-test the injected node through the usual test URL.
    // Without an exit node the tailscale outbound cannot reach
    // the public internet, so a timeout then does not mean
    // 100.x devices are unreachable -- the status line says so.
    private fun TailscaleDesign.testConnection() {
        this@TailscaleActivity.launch {
            setBusy(true, "正在测试连接…")
            try {
                val node = injectedNodeName()

                if (node == null) {
                    setBusy(
                        false,
                        "测试失败：当前配置里没有注入节点，" +
                            "先确认开关开着、auth key 已填并保存、Clash 正在运行。"
                    )
                    return@launch
                }

                withClash {
                    healthCheckProxy(
                        node,
                        uiStore.proxyTestUrl.ifEmpty {
                            "https://www.gstatic.com/generate_204"
                        },
                        8000
                    )
                }

                val tested = withClash {
                    queryProxyGroup("GLOBAL", ProxySort.Default)
                }.proxies.firstOrNull { it.name == node }

                val exitNote = if (values().exitNode.isEmpty()) {
                    "（没设 exit node 时测的是公网链接，不通不代表" +
                        "访问 100.x 设备不通；直接打开群晖的 100.x 地址试最准。）"
                } else {
                    ""
                }

                setBusy(
                    false,
                    when {
                        tested == null ->
                            "测试失败：节点「$node」测完不见了，配置可能刚重载，再试一次。"
                        tested.tested && tested.delay < 65535 ->
                            "测试连接：通，延迟 ${tested.delay} ms（节点「$node」）。$exitNote"
                        else ->
                            "测试连接：不通（节点「$node」超时）。$exitNote"
                    }
                )
                refreshNodeStatus()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                setBusy(
                    false,
                    "测试失败：${e.javaClass.simpleName}: ${e.message}"
                )
            }
        }
    }
}
