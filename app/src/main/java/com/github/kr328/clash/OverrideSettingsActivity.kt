package com.github.kr328.clash

import android.content.pm.PackageManager
import com.github.kr328.clash.common.compat.getDrawableCompat
import com.github.kr328.clash.common.constants.Metadata
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.design.OverrideSettingsDesign
import com.github.kr328.clash.design.model.AppInfo
import com.github.kr328.clash.design.util.toAppInfo
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

class OverrideSettingsActivity : BaseActivity<OverrideSettingsDesign>() {
    override suspend fun main() {
        val configuration = withClash { queryOverride(Clash.OverrideSlot.Persist) }
        val service = ServiceStore(this)

        defer {
            withClash {
                patchOverride(Clash.OverrideSlot.Persist, configuration)
            }
        }

        val design = OverrideSettingsDesign(
            this,
            configuration
        )

        setContentDesign(design)

        while (isActive) {
            select<Unit> {
                events.onReceive {

                }
                design.requests.onReceive {
                    when (it) {
                        OverrideSettingsDesign.Request.ResetOverride -> {
                            if (design.requestResetConfirm()) {
                                defer {
                                    withClash {
                                        // Manual routing rules, chain-proxy
                                        // settings and Tailscale settings
                                        // live in the persist override but
                                        // are not part of these settings;
                                        // keep them.
                                        val app = queryOverride(Clash.OverrideSlot.Persist).app
                                        clearOverride(Clash.OverrideSlot.Persist)
                                        if (!app.manualRules.isNullOrEmpty() ||
                                            !app.dialerProxies.isNullOrEmpty() ||
                                            app.tailscale != null ||
                                            !app.pinnedProxies.isNullOrEmpty() ||
                                            app.extraNodes != null
                                        ) {
                                            val restored =
                                                com.github.kr328.clash.core.model.ConfigurationOverride()
                                            restored.app.manualRules = app.manualRules
                                            restored.app.dialerProxies = app.dialerProxies
                                            restored.app.tailscale = app.tailscale
                                            restored.app.pinnedProxies = app.pinnedProxies
                                            restored.app.extraNodes = app.extraNodes
                                            patchOverride(Clash.OverrideSlot.Persist, restored)
                                        }
                                    }
                                }

                                finish()
                            }
                        }
                    }
                }
            }
        }
    }
}