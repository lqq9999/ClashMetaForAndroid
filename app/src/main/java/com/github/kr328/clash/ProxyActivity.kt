package com.github.kr328.clash

import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.Proxy
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.design.ProxyDesign
import com.github.kr328.clash.design.model.ProxyState
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import kotlinx.coroutines.CancellationException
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

        // Active profile: the continuous auto test interval is set
        // per profile (profiles with residential nodes can test less
        // often). Refreshed on ProfileLoaded below.
        val activeProfile = withProfile { queryActive() }
        var activeProfileUuid = activeProfile?.uuid?.toString()
        val activeProfileName = activeProfile?.name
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
        // Selector groups already auto-switched away from a dead,
        // hidden current proxy: page index -> dead proxy name. Stops
        // concurrent reloads that still see the old selection from
        // patching again; cleared once a reload sees a live selection.
        val autoSwitchedFrom = mutableMapOf<Int, String>()

        val design = ProxyDesign(
            this,
            mode,
            names,
            uiStore,
            activeProfileUuid,
            activeProfileName
        )

        // Auto-test a group when it becomes the displayed page (on
        // entering the proxy page or switching to it), unless its
        // nodes already have fresh delays. Freshness is judged per
        // node, not per group: delay history is stored per proxy in
        // the kernel and shared across groups, so nodes tested via
        // one group are fresh in every nested group containing them
        // (Telegram, TikTok, ... all wrap the same nodes) and must
        // not be re-tested group by group. A pure nested group (no
        // real nodes of its own, only sub-groups / built-ins) never
        // auto-tests: its cards show the shared delay of each
        // sub-group's current node. Otherwise the test is skipped
        // when at least 70% of the real nodes were tested within
        // the last 5 minutes. A manual tap on the lightning button
        // always tests. Treated as a manual test, so the
        // sort-by-delay-after-test setting applies; the timed
        // continuous rounds below stay manual = false and never
        // re-sort.
        val checkingIndices = mutableSetOf<Int>()

        // Merge persisted delay results into a freshly queried group.
        // Kernel delay history is lost when switching profiles reloads
        // the config, so without this every switch blanks the delays
        // and the enter auto-test immediately re-tests everything.
        // Nodes with kernel history keep it (and refresh the cache
        // when writeBack, i.e. not on mid-test polling reloads);
        // nodes without it fall back to the cached delay/time, so
        // display, sorting, hide-timeout and freshness all see the
        // last known result until the scheduled re-test. Sub-group
        // cards are cached by card name like any other proxy; their
        // delay is their leaf node's. No active profile: no cache
        // access at all, so results never leak across profiles.
        fun mergeDelayCache(
            proxies: List<Proxy>,
            writeBack: Boolean
        ): List<Proxy> {
            val uuid = activeProfileUuid

            if (uuid.isNullOrEmpty())
                return proxies

            val cache = uiStore.proxyDelayCacheFor(uuid)
            val updates = mutableMapOf<String, UiStore.DelayCacheEntry>()

            val merged = proxies.map { proxy ->
                if (proxy.tested && proxy.lastTestAt > 0) {
                    if (writeBack) {
                        updates[proxy.name] =
                            UiStore.DelayCacheEntry(proxy.delay, proxy.lastTestAt)
                    }

                    proxy
                } else {
                    cache[proxy.name]?.let { entry ->
                        proxy.copy(
                            delay = entry.delay,
                            tested = true,
                            lastTestAt = entry.lastTestAt
                        )
                    } ?: proxy
                }
            }

            if (writeBack && updates.isNotEmpty())
                uiStore.updateProxyDelayCache(uuid, updates)

            return merged
        }

        fun maybeAutoTestOnEnter(index: Int) {
            if (!uiStore.proxyAutoTestOnEnter || !activityStarted)
                return

            if (index !in names.indices || index in testingIndices ||
                index in checkingIndices
            )
                return

            checkingIndices.add(index)

            launch {
                try {
                    val group = withClash {
                        queryProxyGroup(names[index], ProxySort.Default)
                    }

                    // The page may have been left, or a test started
                    // by hand, while the query was in flight.
                    if (!activityStarted || index in testingIndices)
                        return@launch

                    // Freshness targets: real proxies plus sub-group
                    // cards, whose lastTestAt is their current leaf
                    // node's (shared history). A nested group can
                    // therefore trigger a test when its leaf nodes are
                    // stale, but not again within the window. Built-ins
                    // (DIRECT / REJECT / ...) never count. Cached
                    // results are merged first: after switching back
                    // to a profile the kernel history is gone, but
                    // nodes tested within the window must not be
                    // re-tested just for that.
                    val targets = mergeDelayCache(group.proxies, writeBack = true)
                        .filter {
                            it.isGroup || !it.keepsPosition()
                        }

                    if (targets.isEmpty())
                        return@launch

                    val now = System.currentTimeMillis()

                    // Freshness window: at least 5 minutes, but never
                    // shorter than this profile's continuous-test
                    // interval. A profile set to test every 30 minutes
                    // (e.g. residential nodes) should not get an
                    // enter-triggered test just because 5 minutes
                    // passed; a fast interval keeps the 5-minute floor
                    // so re-entering the page does not spam tests.
                    val windowMs = maxOf(
                        5 * 60_000L,
                        uiStore.proxyAutoTestIntervalSecFor(activeProfileUuid) * 1000L,
                    )

                    // A timestamp in the future (clock changed)
                    // counts as stale rather than fresh forever.
                    val fresh = targets.count {
                        it.lastTestAt in 1..now &&
                            now - it.lastTestAt < windowMs
                    }

                    if (fresh * 10 >= targets.size * 7)
                        return@launch

                    design.requestUrlTestingAt(index, manual = true)
                } finally {
                    checkingIndices.remove(index)
                }
            }
        }

        setContentDesign(design)

        design.requests.send(ProxyDesign.Request.ReloadAll)

        // Initial page: wait a beat so the design has positioned the
        // pager on the last-used group, then auto-test that group.
        // Page switches after this arrive as Request.PageShown.
        launch {
            delay(500)

            if (isActive && names.isNotEmpty())
                maybeAutoTestOnEnter(design.currentPageIndex)
        }

        // Automatic continuous delay test of the currently displayed
        // group. Runs in the activity scope, so it stops when the page is
        // destroyed; it also only fires while the page is in foreground
        // and never overlaps a test that is still running
        // (requestUrlTesting is a no-op while testing).
        launch {
            var lastAutoTestAt = System.currentTimeMillis()
            var lastProfileUuid = activeProfileUuid

            while (isActive) {
                delay(1000)

                // Switching profile restarts the countdown, so the
                // new profile's interval is measured from the switch.
                if (activeProfileUuid != lastProfileUuid) {
                    lastProfileUuid = activeProfileUuid
                    lastAutoTestAt = System.currentTimeMillis()
                }

                // Per-profile interval, re-read every tick so a
                // settings change or profile switch applies at once.
                val intervalSec =
                    uiStore.proxyAutoTestIntervalSecFor(activeProfileUuid)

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
                            activeProfileUuid =
                                withProfile { queryActive() }?.uuid?.toString()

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
                        is ProxyDesign.Request.PageShown -> {
                            maybeAutoTestOnEnter(it.index)
                        }
                        is ProxyDesign.Request.Reload -> {
                            val keepUrlTesting = it.index in testingIndices

                            // A page that is mid-test keeps the
                            // configured order even on a ReloadAll
                            // (e.g. after selecting a proxy in
                            // another group): delay-sorting it now
                            // would make the list jump around. The
                            // test's final reload re-sorts.
                            val sort = (it.sort ?: uiStore.proxySort).let { s ->
                                if (s == ProxySort.Delay && keepUrlTesting)
                                    ProxySort.Default
                                else
                                    s
                            }

                            launch {
                                val group = reloadLock.withPermit {
                                    withClash {
                                        queryProxyGroup(
                                            names[it.index],
                                            // Delay sorting is done
                                            // locally below, after the
                                            // hide-timeout filter, so
                                            // nested groups can keep
                                            // their configured slots.
                                            // Ask the kernel for the
                                            // configured order.
                                            if (sort == ProxySort.Delay) {
                                                ProxySort.Default
                                            } else {
                                                sort
                                            }
                                        )
                                    }
                                }
                                val state = states[it.index]
                                val groupName = names[it.index]

                                state.now = group.now
                                groupTypes[it.index] = group.type

                                // Restore delays kept across profile
                                // switches (kernel history is gone
                                // after a reload). Mid-test polling
                                // reloads merge for display but do
                                // not write the cache back every
                                // 500ms; the final reload writes.
                                val mergedProxies = mergeDelayCache(
                                    group.proxies,
                                    writeBack = !keepUrlTesting
                                )

                                // A selector group whose current proxy
                                // is dead and hidden by the hide-timeout
                                // filter would leave the user on a dead
                                // node they cannot even see: switch to
                                // the fastest live proxy instead. Only
                                // while hiding is on (visible dead
                                // nodes are the user's to judge) and
                                // not mid-test (the
                                // final reload after the test handles
                                // it with fresh results). url-test /
                                // fallback groups have their own
                                // fallback and are left alone.
                                val nowProxy = mergedProxies.firstOrNull { p ->
                                    p.name == group.now
                                }
                                val nowDeadAndHidden =
                                    group.type == "Selector" &&
                                        uiStore.proxyHideTimeout &&
                                        !keepUrlTesting &&
                                        nowProxy != null &&
                                        !nowProxy.keepsPosition() &&
                                        nowProxy.tested &&
                                        nowProxy.delay >= 65535

                                if (!nowDeadAndHidden) {
                                    autoSwitchedFrom.remove(it.index)
                                } else if (autoSwitchedFrom[it.index] != group.now) {
                                    val alive = mergedProxies.filter { p ->
                                        p.tested && p.delay < 65535
                                    }
                                    // Prefer a real proxy; a sub-group
                                    // (delay = its leaf node's) only if
                                    // no real proxy is alive. Built-ins
                                    // (DIRECT / REJECT / ...) never.
                                    val candidate =
                                        alive.filter { p -> !p.keepsPosition() }
                                            .minByOrNull { p -> p.delay }
                                            ?: alive.filter { p -> p.isGroup }
                                                .minByOrNull { p -> p.delay }

                                    if (candidate != null) {
                                        // Claim before suspending so
                                        // racing reloads with the stale
                                        // selection do not patch again.
                                        // No candidate: leave unclaimed,
                                        // a later reload (e.g. after a
                                        // test) may find a live proxy.
                                        autoSwitchedFrom[it.index] = group.now

                                        val switched = withClash {
                                            patchSelector(groupName, candidate.name)
                                        }

                                        if (switched) {
                                            state.now = candidate.name

                                            // Other pages show this
                                            // group as a nested card;
                                            // refresh them all.
                                            design.requests.trySend(
                                                ProxyDesign.Request.ReloadAll
                                            )
                                        }
                                    }
                                }

                                // Optionally hide tested-and-timed-out
                                // proxies, including the one in use and
                                // the pinned one. Sub-groups are never
                                // hidden: their delay means something
                                // else. (The 回家 group used to be
                                // exempt; the user dropped that on
                                // 2026-12-23, so its dead nodes hide
                                // and reappear like any other group.)
                                val visible = if (uiStore.proxyHideTimeout) {
                                    mergedProxies.filter { proxy ->
                                        // Nested groups and built-ins
                                        // (REJECT always "times out")
                                        // are never hidden.
                                        proxy.keepsPosition() ||
                                            !(proxy.tested && proxy.delay >= 65535)
                                    }
                                } else {
                                    mergedProxies
                                }

                                // Sort by delay only real proxies.
                                // Nested groups (Telegram, TikTok,
                                // ...) stay exactly where the
                                // config put them; real proxies are
                                // sorted among their own slots. The
                                // all-nodes group (全部节点 / 所有节点)
                                // is never delay-sorted: it keeps the
                                // configured order, whether the sort
                                // was picked by hand or applied after
                                // a manual test.
                                val proxies = if (sort == ProxySort.Delay &&
                                    !groupName.contains("全部节点") &&
                                    !groupName.contains("所有节点")
                                ) {
                                    sortByDelayKeepingGroups(visible)
                                } else {
                                    visible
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
                            } else {
                                withClash {
                                    patchSelector(names[it.index], it.name)

                                    state.now = it.name
                                }

                                design.requestRedrawVisible()
                            }

                            // Reload every page, not just this one:
                            // this group also appears as a nested
                            // sub-group card (subtitle = current
                            // proxy) in other groups, and those must
                            // update at once instead of on the next
                            // page switch. Reload also makes
                            // now/fixed reflect the kernel (a pinned
                            // but dead proxy is not the one actually
                            // in use). Pages mid-test keep their
                            // progress UI and order via
                            // testingIndices in the Reload handler.
                            design.requests.trySend(
                                ProxyDesign.Request.ReloadAll
                            )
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

                                    // No freshness bookkeeping needed
                                    // here: the kernel stamps every
                                    // node's delay history as it is
                                    // tested, and the enter/switch
                                    // auto test reads those times
                                    // (shared across groups).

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

                                    // The test also covered the leaf
                                    // proxies of nested sub-groups
                                    // (expanded in the kernel), but
                                    // those groups' own pages were
                                    // not refreshed, so their
                                    // dead-and-hidden auto-switch
                                    // check never ran until the user
                                    // opened the page. Reload every
                                    // other page once so the check,
                                    // subtitles and delay cache all
                                    // run now; a page still mid-test
                                    // keeps its order/progress via
                                    // testingIndices in the Reload
                                    // handler. An auto-switch there
                                    // sends ReloadAll, which syncs
                                    // this page's nested card.
                                    names.indices.forEach { idx ->
                                        if (idx != it.index) {
                                            design.requests.trySend(
                                                ProxyDesign.Request.Reload(idx)
                                            )
                                        }
                                    }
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
                        is ProxyDesign.Request.SetDialerProxy -> {
                            chooseDialerProxy(design, it.name)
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
    // Long-pressed a proxy card: offer a chain front, either a
    // policy group or a single proxy. Membership and delays come
    // from the live kernel, so provider members are accounted for
    // here; the Go processor re-checks on every config load.
    // Candidates whose chain would loop back to this proxy (group
    // containing it, or a front whose own front chain returns to
    // it) are excluded, as are provider proxies as single fronts:
    // the kernel's dialer-proxy validation map excludes provider
    // proxies, so pointing at one fails the whole config load.
    private fun chooseDialerProxy(design: ProxyDesign, node: String) {
        launch {
            try {
                val groupNames = withClash { queryProxyGroupNames(false) }
                val groupSet = groupNames.toSet()
                val members = mutableMapOf<String, List<String>>()
                val nowByGroup = mutableMapOf<String, String>()
                val proxiesByName = mutableMapOf<String, Proxy>()

                for (groupName in groupNames) {
                    val group = withClash {
                        queryProxyGroup(groupName, ProxySort.Default)
                    }
                    members[groupName] = group.proxies.map { it.name }
                    nowByGroup[groupName] = group.now
                    group.proxies.forEach { proxy ->
                        proxiesByName.getOrPut(proxy.name) { proxy }
                    }
                }

                val dialers = withClash {
                    queryOverride(Clash.OverrideSlot.Persist)
                        .app.dialerProxies ?: emptyMap()
                }
                val current = dialers[node]

                // Effective front per name: what the kernel reports
                // (covers dialer-proxy baked into the profile),
                // overlaid with the saved chain settings.
                val effectiveFront = mutableMapOf<String, String>()
                proxiesByName.values.forEach { proxy ->
                    if (proxy.dialerProxy.isNotEmpty())
                        effectiveFront[proxy.name] = proxy.dialerProxy
                }
                effectiveFront.putAll(dialers)

                // Would routing through [front] ever come back to
                // [node]? Follows group membership and each
                // member's own front chain.
                fun reachesNode(front: String): Boolean {
                    val visited = mutableSetOf<String>()
                    val stack = mutableListOf(front)

                    while (stack.isNotEmpty()) {
                        val name = stack.removeAt(stack.lastIndex)
                        if (name == node)
                            return true
                        if (!visited.add(name))
                            continue
                        effectiveFront[name]?.let { stack += it }
                        members[name]?.let { stack += it }
                    }

                    return false
                }

                val groupCandidates = groupNames.filter {
                    it != node && !reachesNode(it)
                }

                var providerExcluded = 0
                val nodeCandidates = proxiesByName.values
                    .filter { proxy ->
                        when {
                            proxy.name == node || proxy.isGroup ||
                                proxy.name in groupSet ||
                                proxy.keepsPosition() -> false
                            proxy.providerName.isNotEmpty() -> {
                                providerExcluded++
                                false
                            }
                            else -> !reachesNode(proxy.name)
                        }
                    }
                    .sortedWith(
                        compareBy<Proxy> {
                            when {
                                it.tested && it.delay < 65535 -> 0
                                !it.tested -> 1
                                else -> 2
                            }
                        }.thenBy { it.delay }.thenBy { it.name }
                    )

                fun delayText(proxy: Proxy): String = when {
                    !proxy.tested -> ""
                    proxy.delay >= 65535 -> "（超时）"
                    else -> "（${proxy.delay} ms）"
                }

                val groupItems = groupCandidates.map { groupName ->
                    val mark = if (groupName == current) "✓ " else ""
                    val now = nowByGroup[groupName].orEmpty()
                    val label = if (now.isEmpty()) {
                        "$mark$groupName"
                    } else {
                        "$mark$groupName（当前：$now）"
                    }
                    DialerChoice(label, groupName)
                }
                val nodeItems = nodeCandidates.map { proxy ->
                    val mark = if (proxy.name == current) "✓ " else ""
                    DialerChoice(
                        "$mark${proxy.name}${delayText(proxy)}",
                        proxy.name,
                    )
                }

                val info = buildString {
                    append("节点：$node\n")
                    append("选一个前置策略组或单个节点，这个节点会套着它出去，")
                    append("设置永久保存、切订阅保留。")
                    if (providerExcluded > 0) {
                        append("\n另有 $providerExcluded 个订阅源节点不能作前置")
                        append("（内核限制），未列出；套策略组不受影响。")
                    }
                }

                showDialerProxyDialog(
                    info = info,
                    noneLabel = if (current.isNullOrEmpty()) {
                        "不使用前置（当前）"
                    } else {
                        "不使用前置（取消当前：$current）"
                    },
                    groupItems = groupItems,
                    nodeItems = nodeItems,
                ) { front ->
                    applyDialerProxy(design, node, front)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                design.showToast(
                    "读取前置候选失败：${e.javaClass.simpleName}: ${e.message}",
                    ToastDuration.Long,
                )
            }
        }
    }

    private fun applyDialerProxy(design: ProxyDesign, node: String, front: String?) {
        launch {
            try {
                withClash {
                    val override = queryOverride(Clash.OverrideSlot.Persist)
                    val map = (override.app.dialerProxies ?: emptyMap())
                        .toMutableMap()
                    if (front == null) {
                        map.remove(node)
                    } else {
                        map[node] = front
                    }
                    override.app.dialerProxies = map.ifEmpty { null }
                    patchOverride(Clash.OverrideSlot.Persist, override)
                }

                // patchOverride broadcasts override-changed and the
                // service reloads the config; give it a beat, then
                // refresh the cards so the ⛓ marker updates.
                delay(800)
                design.requests.trySend(ProxyDesign.Request.ReloadAll)
                design.showToast(
                    if (front == null) {
                        "已取消 $node 的前置（配置已重载）"
                    } else {
                        "已设置 $node ⛓ $front（配置已重载）"
                    },
                    ToastDuration.Short,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                design.showToast(
                    "保存前置失败：${e.javaClass.simpleName}: ${e.message}",
                    ToastDuration.Long,
                )
            }
        }
    }

    private data class DialerChoice(val label: String, val front: String)

    // Chain-front picker: info on top, a search box, then a
    // scrollable large-button list -- "no front" first, policy
    // groups, then single proxies (which can number in the
    // hundreds, hence the search filter). Separate from
    // showChoiceDialog so its other callers stay untouched.
    private fun showDialerProxyDialog(
        info: String,
        noneLabel: String,
        groupItems: List<DialerChoice>,
        nodeItems: List<DialerChoice>,
        onPick: (String?) -> Unit,
    ) {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(8))
        }

        layout.addView(TextView(this).apply {
            text = info
            textSize = 15f
            setPadding(0, 0, 0, dp(12))
        })

        val search = EditText(this).apply {
            hint = "搜索策略组或节点"
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }
        layout.addView(search)

        val listLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        layout.addView(listLayout)

        val dialog = AlertDialog.Builder(this)
            .setTitle("链式代理")
            .setView(ScrollView(this).apply { addView(layout) })
            .setNegativeButton("取消", null)
            .create()

        fun choiceButton(label: String, front: String?) = Button(this).apply {
            text = label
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
                onPick(front)
            }
        }

        fun sectionHeader(text: String) = TextView(this).apply {
            this.text = text
            textSize = 14f
            setPadding(dp(4), dp(8), 0, dp(8))
        }

        fun rebuild(query: String) {
            listLayout.removeAllViews()

            // "No front" stays reachable whatever the search says.
            listLayout.addView(choiceButton(noneLabel, null))

            val groups = groupItems.filter {
                query.isEmpty() || it.front.contains(query, ignoreCase = true)
            }
            if (groups.isNotEmpty()) {
                listLayout.addView(sectionHeader("策略组"))
                groups.forEach {
                    listLayout.addView(choiceButton(it.label, it.front))
                }
            }

            val nodes = nodeItems.filter {
                query.isEmpty() || it.front.contains(query, ignoreCase = true)
            }
            if (nodes.isNotEmpty()) {
                listLayout.addView(sectionHeader("单个节点"))
                nodes.forEach {
                    listLayout.addView(choiceButton(it.label, it.front))
                }
            }

            if (groups.isEmpty() && nodes.isEmpty()) {
                listLayout.addView(sectionHeader("没有匹配的策略组或节点"))
            }
        }

        rebuild("")

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(
                s: CharSequence?, start: Int, count: Int, after: Int,
            ) = Unit

            override fun onTextChanged(
                s: CharSequence?, start: Int, before: Int, count: Int,
            ) {
                rebuild(s?.toString()?.trim().orEmpty())
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })

        dialog.show()
    }

    // Info text on top, scrollable large-button list below (same
    // shape as the live-connections target picker).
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

}

/**
 * Stable-sorts real proxies by delay within the slots they already
 * occupy, leaving nested groups at their configured positions. A list
 * of only groups therefore keeps the configured order unchanged, and
 * equal delays (untested / timed out) keep their relative order.
 */
// Nested groups and built-in pseudo proxies (DIRECT / REJECT / PASS
// etc.) are not real nodes: they keep their configured positions during
// delay sorting and are never hidden by the hide-timeout filter
// (REJECT would always look timed out).
private fun Proxy.keepsPosition(): Boolean = isGroup || type in setOf(
    "Direct", "Reject", "RejectDrop", "Compatible",
    "Pass", "PassRule", "Rematch", "Dns",
)

private fun sortByDelayKeepingGroups(proxies: List<Proxy>): List<Proxy> {
    val sorted = proxies.filter { !it.keepsPosition() }.sortedBy { it.delay }
    var next = 0

    return proxies.map { proxy ->
        if (proxy.keepsPosition()) proxy else sorted[next++]
    }
}
