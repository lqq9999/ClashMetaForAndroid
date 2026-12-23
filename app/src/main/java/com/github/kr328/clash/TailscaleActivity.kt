package com.github.kr328.clash

import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.ConfigurationOverride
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
        )

        setContentDesign(design)

        while (isActive) {
            select<Unit> {
                events.onReceive { }
                design.requests.onReceive {
                    when (it) {
                        TailscaleDesign.Request.Save -> design.save()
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
                    )
                    patchOverride(Clash.OverrideSlot.Persist, override)
                }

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
}
