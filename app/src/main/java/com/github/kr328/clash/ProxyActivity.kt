package com.github.kr328.clash

import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.Proxy
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.design.ProxyDesign
import com.github.kr328.clash.design.model.ProxyState
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

class ProxyActivity : BaseActivity<ProxyDesign>() {
    override suspend fun main() {
        val mode = withClash { queryOverride(Clash.OverrideSlot.Session).mode }
        val names = withClash { queryProxyGroupNames(uiStore.proxyExcludeNotSelectable) }
        val states = List(names.size) { ProxyState("?") }
        // Group type per page, refreshed on every Reload. url-test and
        // fallback groups are selectable too: tapping a proxy pins it,
        // tapping the pinned proxy again unpins it.
        val groupTypes = MutableList(names.size) { "" }
        val unorderedStates = names.indices.map { names[it] to states[it] }.toMap()
        val reloadLock = Semaphore(10)
        // Groups with a delay test currently running. Reloads for these
        // groups are progressive refreshes and must keep the progress UI.
        val testingIndices = mutableSetOf<Int>()

        val design = ProxyDesign(
            this,
            mode,
            names,
            uiStore
        )

        setContentDesign(design)

        design.requests.send(ProxyDesign.Request.ReloadAll)

        // Automatic continuous delay test of the currently displayed
        // group. Runs in the activity scope, so it stops when the page is
        // destroyed; it also only fires while the page is in foreground
        // and never overlaps a test that is still running
        // (requestUrlTesting is a no-op while testing).
        launch {
            var lastAutoTestAt = System.currentTimeMillis()

            while (isActive) {
                delay(1000)

                val intervalSec = uiStore.proxyAutoTestIntervalSec

                if (intervalSec <= 0 || names.isEmpty()) {
                    lastAutoTestAt = System.currentTimeMillis()

                    continue
                }

                val now = System.currentTimeMillis()

                if (now - lastAutoTestAt >= intervalSec * 1000L) {
                    lastAutoTestAt = now

                    if (activityStarted)
                        design.requestUrlTesting(manual = false)
                }
            }
        }

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ProfileLoaded -> {
                            val newNames = withClash {
                                queryProxyGroupNames(uiStore.proxyExcludeNotSelectable)
                            }

                            if (newNames != names) {
                                startActivity(ProxyActivity::class.intent)

                                finish()
                            }
                        }
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        ProxyDesign.Request.ReLaunch -> {
                            startActivity(ProxyActivity::class.intent)

                            finish()
                        }
                        ProxyDesign.Request.ReloadAll -> {
                            names.indices.forEach { idx ->
                                design.requests.trySend(ProxyDesign.Request.Reload(idx))
                            }
                        }
                        is ProxyDesign.Request.Reload -> {
                            val keepUrlTesting = it.index in testingIndices

                            launch {
                                val group = reloadLock.withPermit {
                                    withClash {
                                        queryProxyGroup(
                                            names[it.index],
                                            it.sort ?: uiStore.proxySort
                                        )
                                    }
                                }
                                val state = states[it.index]

                                state.now = group.now
                                groupTypes[it.index] = group.type

                                // Optionally hide tested-and-timed-out
                                // proxies, but never the one in use or
                                // the pinned one.
                                val proxies = if (uiStore.proxyHideTimeout) {
                                    group.proxies.filter { proxy ->
                                        proxy.name == group.now ||
                                            proxy.name == group.fixed ||
                                            !(proxy.tested && proxy.delay >= 65535)
                                    }
                                } else {
                                    group.proxies
                                }

                                design.updateGroup(
                                    it.index,
                                    proxies,
                                    group.type == "Selector" ||
                                        group.type == "URLTest" ||
                                        group.type == "Fallback",
                                    state,
                                    unorderedStates,
                                    group.fixed,
                                    keepUrlTesting
                                )
                            }
                        }
                        is ProxyDesign.Request.Select -> {
                            val state = states[it.index]
                            val type = groupTypes[it.index]

                            if (type == "URLTest" || type == "Fallback") {
                                if (state.fixed == it.name) {
                                    // Tap the pinned proxy again to
                                    // unpin and return to automatic
                                    // fastest selection.
                                    withClash {
                                        patchSelector(names[it.index], "")
                                    }

                                    state.fixed = ""
                                } else {
                                    withClash {
                                        patchSelector(names[it.index], it.name)
                                    }

                                    state.fixed = it.name
                                    state.now = it.name
                                }

                                design.requestRedrawVisible()

                                // Reload so now/fixed reflect the
                                // kernel (a pinned but dead proxy is
                                // not the one actually in use).
                                design.requests.trySend(
                                    ProxyDesign.Request.Reload(it.index)
                                )
                            } else {
                                withClash {
                                    patchSelector(names[it.index], it.name)

                                    state.now = it.name
                                }

                                design.requestRedrawVisible()
                            }
                        }
                        is ProxyDesign.Request.UrlTest -> {
                            launch {
                                testingIndices.add(it.index)

                                // While testing, keep a stable order:
                                // progressive reloads must not sort by
                                // delay or the list jumps around.
                                val pollingSort = if (uiStore.proxySort == ProxySort.Delay) {
                                    ProxySort.Default
                                } else {
                                    uiStore.proxySort
                                }

                                // Refresh while testing so finished
                                // proxies show their delay immediately
                                // instead of waiting for the whole group.
                                val polling = launch {
                                    while (isActive) {
                                        delay(500)

                                        design.requests.trySend(
                                            ProxyDesign.Request.Reload(it.index, pollingSort)
                                        )
                                    }
                                }

                                try {
                                    withClash {
                                        healthCheck(
                                            names[it.index],
                                            uiStore.proxyTestUrl,
                                            uiStore.proxyTestTimeoutSec * 1000
                                        )
                                    }
                                } finally {
                                    polling.cancel()

                                    testingIndices.remove(it.index)

                                    // Only a manual test re-sorts (and
                                    // persists the sort mode); automatic
                                    // rounds keep the current order.
                                    val finalSort = if (it.manual && uiStore.proxyAutoSortByDelay) {
                                        uiStore.proxySort = ProxySort.Delay

                                        ProxySort.Delay
                                    } else if (it.manual) {
                                        null
                                    } else {
                                        pollingSort
                                    }

                                    design.requests.send(
                                        ProxyDesign.Request.Reload(it.index, finalSort)
                                    )
                                }
                            }
                        }
                        is ProxyDesign.Request.UrlTestProxy -> {
                            if (design.isProxyTesting(it.name)) {
                                // Already testing this proxy; ignore taps.
                            } else launch {
                                design.setProxyTesting(it.index, it.name, true)

                                testingIndices.add(it.index)

                                try {
                                    withClash {
                                        healthCheckProxy(
                                            it.name,
                                            uiStore.proxyTestUrl,
                                            uiStore.proxyTestTimeoutSec * 1000
                                        )
                                    }
                                } finally {
                                    testingIndices.remove(it.index)

                                    design.setProxyTesting(it.index, it.name, false)

                                    design.requests.send(
                                        ProxyDesign.Request.Reload(it.index)
                                    )
                                }
                            }
                        }
                        is ProxyDesign.Request.PatchMode -> {
                            design.showModeSwitchTips()

                            withClash {
                                val o = queryOverride(Clash.OverrideSlot.Session)

                                o.mode = it.mode

                                patchOverride(Clash.OverrideSlot.Session, o)
                            }
                        }
                    }
                }
            }
        }
    }
}