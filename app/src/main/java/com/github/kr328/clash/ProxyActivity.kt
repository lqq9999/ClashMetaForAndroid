package com.github.kr328.clash

import android.graphics.Color
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.Proxy
import com.github.kr328.clash.core.model.ExitGeo
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.design.ProxyDesign
import com.github.kr328.clash.design.component.SpeedDisplay
import com.github.kr328.clash.design.model.ProxyState
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.store.ExitGeoEntry
import com.github.kr328.clash.design.store.ProxyFlags
import com.github.kr328.clash.design.store.ProxyRanking
import com.github.kr328.clash.design.store.ProxySortMode
import com.github.kr328.clash.design.store.RankNode
import com.github.kr328.clash.design.store.SpeedCacheEntry
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.util.ProxyConfigParser
import com.github.kr328.clash.util.SpeedTestSource
import com.github.kr328.clash.util.runSpeedTestWithFallback
import com.github.kr328.clash.util.speedTestErrorText
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

class ProxyActivity : BaseActivity<ProxyDesign>() {
    // Mirrors of main() locals the member helpers below need.
    private var designRef: ProxyDesign? = null
    private var groupNamesRef: List<String> = emptyList()
    private var activeUuidRef: String? = null
    private var activeNameRef: String? = null
    private var searchQuery: String = ""

    // Real speed test run state (one at a time; the kernel also
    // refuses a second). Survives closing the progress dialog:
    // the menu entry reopens it. Leaving the page cancels via the
    // activity scope.
    private class SpeedRun(
        val groupIndex: Int,
        val groupName: String,
        val profileUuid: String?,
        val total: Int,
        val single: Boolean,
    ) {
        var done: Int = 0
        var success: Int = 0
        val failures = mutableListOf<Pair<String, String>>()
        // This round's successes (name -> peak MB/s), shown
        // sorted fastest-first in the finished dialog.
        val results = mutableListOf<Pair<String, Double>>()
        var currentName: String = ""
        var currentMbps: Double = 0.0
        var peakMbps: Double = 0.0
        var note: String = ""
        var stopping: Boolean = false
        var finished: Boolean = false
        var cancelled: Boolean = false
    }

    private var speedRun: SpeedRun? = null
    private var speedJob: Job? = null
    private var speedDialog: AlertDialog? = null
    private var speedDialogText: TextView? = null
    private var speedDialogStop: Button? = null

    // Session-only speed failures (name -> plain reason), shown as
    // an em dash on the card. Not persisted: a failure never
    // replaces the stored result, and after a restart an old
    // failure is not news.
    private val speedFailures = mutableMapOf<String, String>()

    // Exit-IP lookup state. The automatic flag lookup runs one
    // node at a time, never while a delay or speed test runs, and
    // a node that failed this session is not retried (no error
    // spam); successful results persist in UiStore.
    private var exitGeoJob: Job? = null
    private val exitGeoQueued = mutableSetOf<String>()
    private val exitGeoFailed = mutableSetOf<String>()
    private var delayTestingCount = 0

    // In-memory combined-selection cooldown, backing the persisted
    // record when there is no active profile to key it by.
    private val combinedCooldownMemory = mutableMapOf<String, Long>()

    // Frozen display order per page while a test runs: page index
    // to (owner, names in pre-test order). Reloads during the test
    // keep this order and only update delay numbers / selection /
    // hide-timeout filtering, so url-test groups whose kernel
    // "now" keeps changing do not make the list jump around; the
    // final reload after the test sorts once. Hide-timeout still
    // applies in real time (timed-out nodes disappear one by one).
    private val frozenOrders = mutableMapOf<Int, Pair<String, List<String>>>()

    private fun freezeOrder(index: Int, owner: String) {
        if (index in frozenOrders)
            return

        val order = designRef?.orderNames(index).orEmpty()

        if (order.isNotEmpty())
            frozenOrders[index] = owner to order
    }

    private fun unfreezeOrder(index: Int, owner: String) {
        if (frozenOrders[index]?.first == owner)
            frozenOrders.remove(index)
    }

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

        designRef = design
        groupNamesRef = names
        activeUuidRef = activeProfileUuid
        activeNameRef = activeProfileName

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

            // A real speed test is saturating nodes one by one;
            // delay tests during it would measure the download.
            if (speedRun?.finished == false)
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

        // Restore manually pinned url-test/fallback proxies: the
        // kernel fixed state does not survive a restart or config
        // reload, the persist override does.
        replayPinnedProxies()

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

                    if (activityStarted && speedRun?.finished != false)
                        design.requestUrlTesting(manual = false)
                }
            }
        }

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ProfileLoaded -> {
                            // Switching profile cancels a running
                            // speed test; the in-flight node is
                            // discarded, finished nodes keep their
                            // recorded result under the old profile.
                            if (speedRun?.finished == false) {
                                speedRun?.stopping = true
                                speedJob?.cancel()
                            }
                            speedFailures.clear()

                            activeProfileUuid =
                                withProfile { queryActive() }?.uuid?.toString()
                            activeUuidRef = activeProfileUuid

                            val newNames = withClash {
                                queryProxyGroupNames(uiStore.proxyExcludeNotSelectable)
                            }

                            if (newNames != names) {
                                startActivity(ProxyActivity::class.intent)

                                finish()
                            } else {
                                // Same groups, new profile: restore
                                // manual pins for it and refresh.
                                replayPinnedProxies()
                                design.requests.trySend(
                                    ProxyDesign.Request.ReloadAll
                                )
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
                            // another group): sorting it by fresh
                            // delays now would make the list jump
                            // around. Name order is stable and may
                            // stay. The test's final reload re-sorts.
                            val sort = (it.sort ?: uiStore.proxySortMode).let { s ->
                                if (keepUrlTesting &&
                                    s != ProxySortMode.Default &&
                                    s != ProxySortMode.Name
                                ) {
                                    ProxySortMode.Default
                                } else {
                                    s
                                }
                            }

                            launch {
                                val group = reloadLock.withPermit {
                                    withClash {
                                        // All sorting is local, after
                                        // the hide-timeout filter, so
                                        // nested groups keep their
                                        // configured slots. Ask the
                                        // kernel for configured order.
                                        queryProxyGroup(
                                            names[it.index],
                                            ProxySort.Default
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
                                val pinnedList = uiStore.manualPinnedFor(
                                    activeProfileUuid, groupName
                                )
                                val pinnedSet = pinnedList.toSet()

                                val nowProxy = mergedProxies.firstOrNull { p ->
                                    p.name == group.now
                                }
                                // A manually top-pinned current proxy
                                // stays visible when dead (hide
                                // exemption), so it is not switched
                                // away from behind the user's back.
                                val nowDeadAndHidden =
                                    group.type == "Selector" &&
                                        uiStore.proxyHideTimeout &&
                                        !keepUrlTesting &&
                                        group.now !in pinnedSet &&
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
                                        // are never hidden, and neither
                                        // are manually top-pinned
                                        // proxies, in any sort mode.
                                        proxy.keepsPosition() ||
                                            proxy.name in pinnedSet ||
                                            !(proxy.tested && proxy.delay >= 65535)
                                    }
                                } else {
                                    mergedProxies
                                }

                                // Sort only real proxies. Nested
                                // groups (Telegram, TikTok, ...)
                                // stay exactly where the config put
                                // them; real proxies are sorted
                                // among their own slots (manual
                                // top-pins are the one exception
                                // in every mode: they form a
                                // segment at the very front). The
                                // all-nodes group (全部节点 / 所有节点)
                                // is never sorted in any mode,
                                // top-pins included: it keeps the
                                // configured order.
                                val speedCache =
                                    uiStore.proxySpeedCacheFor(activeProfileUuid)
                                val isAllNodes =
                                    groupName.contains("全部节点") ||
                                        groupName.contains("所有节点")
                                val frozen = frozenOrders[it.index]?.second
                                val sorted = when {
                                    frozen != null -> {
                                        // Test running on this page:
                                        // keep the pre-test order,
                                        // whatever the sort mode.
                                        // Names not in the snapshot
                                        // (new nodes) go last.
                                        val rank = frozen.withIndex()
                                            .associate { (i, name) -> name to i }

                                        visible.sortedBy {
                                            rank[it.name] ?: Int.MAX_VALUE
                                        }
                                    }
                                    isAllNodes -> visible
                                    sort == ProxySortMode.Default &&
                                        pinnedList.isEmpty() -> visible
                                    else -> sortKeepingGroups(
                                        visible, sort, pinnedList, speedCache
                                    )
                                }

                                // Search filters last, and only the
                                // displayed page, so hide/sort and
                                // other pages are untouched.
                                val proxies = if (searchQuery.isNotEmpty() &&
                                    it.index == design.currentPageIndex
                                ) {
                                    sorted.filter { proxy ->
                                        ProxyRanking.matchesSearch(
                                            proxy.name, proxy.title, searchQuery
                                        )
                                    }
                                } else {
                                    sorted
                                }

                                // Flag prefix is display-only:
                                // title changes, the real name
                                // (selection, caches, search)
                                // does not.
                                val flagOverrides =
                                    uiStore.flagOverridesFor(activeProfileUuid)
                                val autoFlag =
                                    uiStore.autoFlagFor(activeProfileUuid)
                                val exitGeoCache =
                                    uiStore.exitGeoFor(activeProfileUuid)
                                val displayProxies = if (autoFlag ||
                                    flagOverrides.isNotEmpty()
                                ) {
                                    proxies.map { proxy ->
                                        if (proxy.keepsPosition()) {
                                            proxy
                                        } else {
                                            // Detect from the real
                                            // name, prefix the title
                                            // (they can differ).
                                            val override =
                                                flagOverrides[proxy.name]
                                            val code = ProxyFlags.effectiveCode(
                                                proxy.name, override, autoFlag,
                                                exitGeoCache[proxy.name]
                                                    ?.countryCode
                                            )
                                            val title = when {
                                                code == null -> proxy.title
                                                override == null &&
                                                    ProxyFlags.hasFlagPrefix(
                                                        proxy.title
                                                    ) -> proxy.title
                                                else ->
                                                    "${ProxyFlags.flagEmoji(code)} ${proxy.title}"
                                            }

                                            proxy.copy(title = title)
                                        }
                                    }
                                } else {
                                    proxies
                                }

                                // Auto-flag on and the name says
                                // nothing: look the exit country
                                // up through the node itself,
                                // one at a time, cached in
                                // UiStore. Manual choices are
                                // never candidates, so a lookup
                                // can never overwrite them.
                                if (autoFlag && !keepUrlTesting) {
                                    scheduleExitGeoFlagLookup(
                                        proxies.filter { proxy ->
                                            !proxy.keepsPosition() &&
                                                flagOverrides[proxy.name] == null &&
                                                ProxyFlags.detect(proxy.name) == null &&
                                                !ProxyFlags.hasFlagPrefix(proxy.title) &&
                                                exitGeoCache[proxy.name] == null
                                        }.map { it.name }
                                    )
                                }

                                design.updateGroup(
                                    it.index,
                                    displayProxies,
                                    group.type == "Selector" ||
                                        group.type == "URLTest" ||
                                        group.type == "Fallback",
                                    state,
                                    unorderedStates,
                                    group.fixed,
                                    keepUrlTesting,
                                    buildSpeedDisplays(proxies, speedCache),
                                    pinnedSet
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
                                    // fastest selection. This is a
                                    // manual unpin even when the pin
                                    // came from combined selection:
                                    // drop both records so nothing
                                    // re-pins it behind the user.
                                    withClash {
                                        patchSelector(names[it.index], "")
                                    }

                                    state.fixed = ""
                                    uiStore.clearAutoPinFor(
                                        activeProfileUuid, names[it.index]
                                    )
                                    syncManualPin(names[it.index], null)
                                } else {
                                    withClash {
                                        patchSelector(names[it.index], it.name)
                                    }

                                    state.fixed = it.name
                                    state.now = it.name

                                    // Manual pin: persist across
                                    // restarts, and combined
                                    // selection must not override it.
                                    uiStore.clearAutoPinFor(
                                        activeProfileUuid, names[it.index]
                                    )
                                    syncManualPin(names[it.index], it.name)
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
                                delayTestingCount++

                                // Freeze the pre-test order for the
                                // whole round (see frozenOrders).
                                freezeOrder(it.index, "delay")

                                // While testing, keep a stable order:
                                // progressive reloads must not sort by
                                // fresh delays or the list jumps
                                // around. Name order is stable.
                                val pollingSort =
                                    if (uiStore.proxySortMode == ProxySortMode.Name) {
                                        ProxySortMode.Name
                                    } else {
                                        ProxySortMode.Default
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
                                    delayTestingCount--
                                    unfreezeOrder(it.index, "delay")

                                    // No freshness bookkeeping needed
                                    // here: the kernel stamps every
                                    // node's delay history as it is
                                    // tested, and the enter/switch
                                    // auto test reads those times
                                    // (shared across groups).

                                    // The chosen sort mode decides:
                                    // delay / combined / pinned /
                                    // speed re-sort once here with
                                    // the fresh results (the order
                                    // stayed frozen during the
                                    // test); default keeps the
                                    // configured order and name
                                    // stays alphabetical. A test
                                    // never switches the sort mode
                                    // behind the user's back.
                                    val finalSort = uiStore.proxySortMode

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

                                    // Fresh delays may change the
                                    // combined best of this group.
                                    evaluateCombined(it.index)
                                }
                            }
                        }
                        is ProxyDesign.Request.UrlTestProxy -> {
                            if (design.isProxyTesting(it.name)) {
                                // Already testing this proxy; ignore taps.
                            } else launch {
                                design.setProxyTesting(it.index, it.name, true)

                                testingIndices.add(it.index)
                                delayTestingCount++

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
                                    delayTestingCount--

                                    design.setProxyTesting(it.index, it.name, false)

                                    design.requests.send(
                                        ProxyDesign.Request.Reload(it.index)
                                    )

                                    evaluateCombined(it.index)
                                }
                            }
                        }
                        is ProxyDesign.Request.SetDialerProxy -> {
                            chooseDialerProxy(design, it.name)
                        }
                        is ProxyDesign.Request.SearchChanged -> {
                            searchQuery = it.query.trim()

                            design.requests.trySend(
                                ProxyDesign.Request.Reload(design.currentPageIndex)
                            )
                        }
                        is ProxyDesign.Request.EditManualPinned -> {
                            editManualPinned(it.index)
                        }
                        ProxyDesign.Request.SpeedTestAll -> {
                            startSpeedTestBatch(onlyMissing = false)
                        }
                        ProxyDesign.Request.SpeedTestMissing -> {
                            startSpeedTestBatch(onlyMissing = true)
                        }
                        ProxyDesign.Request.SpeedTestSource -> {
                            showSpeedTestSourceDialog()
                        }
                        ProxyDesign.Request.SpeedTestDuration -> {
                            showSpeedTestDurationDialog()
                        }
                        ProxyDesign.Request.SpeedTestProgress -> {
                            showSpeedProgressDialog()
                        }
                        is ProxyDesign.Request.CombinedSelect -> {
                            if (it.enabled) {
                                evaluateCombined(design.currentPageIndex)
                            } else {
                                releaseAutoPins()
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
    // Merge persisted delays into queried proxies (kernel history
    // is lost on profile switch). Member version of the Reload
    // handler's merge, for candidate collection and evaluation.
    private fun mergeDelayCacheMember(proxies: List<Proxy>): List<Proxy> {
        val uuid = activeUuidRef

        if (uuid.isNullOrEmpty())
            return proxies

        val cache = uiStore.proxyDelayCacheFor(uuid)

        return proxies.map { proxy ->
            if (proxy.tested) {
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
    }

    // Display name with flag prefix for dialogs/lists; the real
    // name is never changed.
    private fun flaggedName(name: String): String {
        val overrides = uiStore.flagOverridesFor(activeUuidRef)

        return ProxyFlags.displayName(
            name, overrides[name], uiStore.autoFlagFor(activeUuidRef),
            uiStore.exitGeoEntryFor(activeUuidRef, name)?.countryCode
        )
    }

    // "延迟 · 速度 · 协议" suffix for list rows; speed only when
    // a result exists.
    private fun nodeMetaText(proxy: Proxy): String {
        val delay = when {
            !proxy.tested -> "未测"
            proxy.delay >= 65535 -> "超时"
            else -> "${proxy.delay} ms"
        }
        val speed = uiStore.proxySpeedFor(activeUuidRef, proxy.name)
            ?.let {
                String.format(Locale.US, "%.1f MB/s", it.mbps)
            }
        val parts = mutableListOf(delay)

        if (speed != null)
            parts.add(speed)

        parts.add(proxy.type)

        return parts.joinToString(" · ")
    }

    // ---- Manual pin persistence (url-test / fallback) ----

    // Serializes the read-modify-write below so two quick pin
    // taps cannot lose each other's entry or collide on the tmp
    // file.
    private val manualPinMutex = Mutex()

    // Persist or clear a manual pin in the persist override
    // (pinned-proxies, group -> proxy), which rides along in the
    // WebDAV backup. Written straight to override.json instead of
    // patchOverride: that broadcasts a config reload, which would
    // clear the kernel fixed state (and delay history) on every
    // pin tap. The pin itself is applied via patchSelector, so no
    // reload is needed for it to take effect.
    private fun syncManualPin(group: String, proxy: String?) {
        launch {
            manualPinMutex.withLock {
            try {
                val file = File(filesDir, "clash/override.json")
                // org.json read-modify-write, same pattern as
                // BackupManager's tailscale handling: the app
                // module has no kotlinx-serialization dependency,
                // and editing the raw JSON keeps every other
                // override key (known or not) untouched.
                val root = try {
                    if (file.exists()) {
                        JSONObject(file.readText(Charsets.UTF_8))
                    } else {
                        JSONObject()
                    }
                } catch (e: Exception) {
                    // Unreadable override: do not clobber it with a
                    // near-empty one just to store a pin.
                    return@launch
                }

                val app = root.optJSONObject("clash-for-android")
                    ?: JSONObject().also {
                        root.put("clash-for-android", it)
                    }
                val pinned = app.optJSONObject("pinned-proxies")
                    ?: JSONObject().also {
                        app.put("pinned-proxies", it)
                    }

                if (proxy == null) {
                    pinned.remove(group)
                } else {
                    pinned.put(group, proxy)
                }

                if (pinned.length() == 0) {
                    app.remove("pinned-proxies")
                }

                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "override.json.tmp")
                tmp.writeText(root.toString(), Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(tmp.readText())
                    tmp.delete()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Pin still applies for this session; persistence
                // failure is not worth interrupting the user.
            }
            }
        }
    }

    // Re-apply manual pins after a restart / config reload /
    // profile switch. Groups or proxies absent from the current
    // profile are skipped silently; a group already fixed to the
    // target is left alone.
    private fun replayPinnedProxies() {
        launch {
            try {
                val pinned = withClash {
                    queryOverride(Clash.OverrideSlot.Persist)
                        .app.pinnedProxies ?: emptyMap()
                }

                if (pinned.isEmpty())
                    return@launch

                val allGroups = withClash { queryProxyGroupNames(false) }
                var changed = false

                for ((groupName, proxyName) in pinned) {
                    if (groupName !in allGroups)
                        continue

                    val group = withClash {
                        queryProxyGroup(groupName, ProxySort.Default)
                    }

                    if (group.type != "URLTest" && group.type != "Fallback")
                        continue

                    if (group.fixed == proxyName)
                        continue

                    if (group.proxies.none { it.name == proxyName })
                        continue

                    if (withClash { patchSelector(groupName, proxyName) })
                        changed = true
                }

                if (changed)
                    designRef?.requests?.trySend(ProxyDesign.Request.ReloadAll)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Clash not running yet etc.: pins replay on the
                // next profile load / page entry.
            }
        }
    }

    // ---- Combined auto-selection ----

    // Evaluate one group after a delay or speed test (or when the
    // switch is turned on). Only the tested/displayed group is
    // evaluated; nested groups wrapping the same nodes are picked
    // up when they are displayed and tested, which keeps this
    // from patching groups the user is not looking at.
    private fun evaluateCombined(index: Int) {
        if (!uiStore.proxyCombinedSelect)
            return

        if (index !in groupNamesRef.indices)
            return

        launch {
            try {
                val groupName = groupNamesRef[index]
                val group = withClash {
                    queryProxyGroup(groupName, ProxySort.Default)
                }

                if (group.type != "Selector" &&
                    group.type != "URLTest" &&
                    group.type != "Fallback"
                ) {
                    return@launch
                }

                // Manual pin wins, always: either recorded in the
                // persist override, or a fixed node combined
                // selection did not pin itself.
                val manualPinned = withClash {
                    queryOverride(Clash.OverrideSlot.Persist)
                        .app.pinnedProxies ?: emptyMap()
                }
                val autoRecord = uiStore.autoPinFor(activeUuidRef, groupName)

                if (groupName in manualPinned)
                    return@launch

                if (group.fixed.isNotEmpty() &&
                    group.fixed != autoRecord?.node
                ) {
                    return@launch
                }

                val speedCache = uiStore.proxySpeedCacheFor(activeUuidRef)
                val nodes = mergeDelayCacheMember(group.proxies)
                    .filter { !it.keepsPosition() }
                    .map { it.toRankNode(speedCache) }
                val now = System.currentTimeMillis()
                val best = ProxyRanking.combinedBest(nodes, now)
                    ?: return@launch

                // Whole group without known speed never pins:
                // combinedBest already returns null then.
                val currentName = if (group.type == "Selector") {
                    group.now
                } else {
                    group.fixed.ifEmpty { group.now }
                }
                val current = nodes.firstOrNull { it.name == currentName }

                // Current is a sub-group / built-in: respect that
                // structure instead of yanking to a real node.
                if (current == null)
                    return@launch

                if (best.name == currentName)
                    return@launch

                if (!ProxyRanking.clearlyBetter(current, best, nodes, now))
                    return@launch

                val lastSwitch = maxOf(
                    autoRecord?.lastSwitchAt ?: 0L,
                    combinedCooldownMemory[groupName] ?: 0L
                )

                if (now - lastSwitch < ProxyRanking.COMBINED_COOLDOWN_MS)
                    return@launch

                val switched = withClash {
                    patchSelector(groupName, best.name)
                }

                if (!switched)
                    return@launch

                combinedCooldownMemory[groupName] = now
                uiStore.setAutoPinFor(
                    activeUuidRef,
                    groupName,
                    // Selector groups have no pin to release later;
                    // only the cooldown time is recorded.
                    if (group.type == "Selector") "" else best.name,
                    now
                )

                designRef?.showToast(
                    "综合选择：$groupName 已切到 ${best.name}",
                    ToastDuration.Short
                )
                designRef?.requests?.trySend(ProxyDesign.Request.ReloadAll)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Evaluation is best-effort; a failed query must
                // not break the test flow that triggered it.
            }
        }
    }

    // Turning combined selection off releases every auto-pin it
    // made (manual pins stay). Selector groups keep their current
    // node; there is nothing to un-select.
    private fun releaseAutoPins() {
        launch {
            try {
                val allGroups = withClash { queryProxyGroupNames(false) }
                var changed = false

                for (groupName in allGroups) {
                    val record = uiStore.autoPinFor(activeUuidRef, groupName)
                        ?: continue

                    if (record.node.isEmpty()) {
                        uiStore.clearAutoPinFor(activeUuidRef, groupName)
                        continue
                    }

                    val group = withClash {
                        queryProxyGroup(groupName, ProxySort.Default)
                    }

                    if (group.fixed == record.node) {
                        if (withClash { patchSelector(groupName, "") })
                            changed = true
                    }

                    uiStore.clearAutoPinFor(activeUuidRef, groupName)
                }

                if (changed) {
                    designRef?.showToast(
                        "已解除综合选择的自动钉住",
                        ToastDuration.Short
                    )
                    designRef?.requests?.trySend(
                        ProxyDesign.Request.ReloadAll
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
            }
        }
    }

    // ---- Manual top-pin editor ----

    // Long-pressed a group tab: choose which real proxies are
    // top-pinned in that group and their order (up/down buttons;
    // drag in a dialog list is fiddly and this is reliable).
    // Saved per profile + group in UiStore (WebDAV via ui.xml).
    private fun editManualPinned(index: Int) {
        if (index !in groupNamesRef.indices)
            return

        val groupName = groupNamesRef[index]

        launch {
            try {
                val group = withClash {
                    queryProxyGroup(groupName, ProxySort.Default)
                }
                val realNodes = mergeDelayCacheMember(group.proxies)
                    .filter { !it.keepsPosition() }

                if (realNodes.isEmpty()) {
                    designRef?.showToast(
                        "这个组没有可置顶的节点",
                        ToastDuration.Short
                    )
                    return@launch
                }

                val byName = realNodes.associateBy { it.name }
                val pinned = uiStore.manualPinnedFor(activeUuidRef, groupName)
                    .filter { it in byName }
                    .toMutableList()

                val density = resources.displayMetrics.density
                fun dp(value: Int) = (value * density).toInt()

                val layout = LinearLayout(this@ProxyActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(20), dp(12), dp(20), dp(8))
                }
                val info = TextView(this@ProxyActivity).apply {
                    text = buildString {
                        append("勾选要置顶的节点，置顶段内按这里的顺序排")
                        append("（任何排序方式都固定在最前）；")
                        append("置顶节点超时也不会被隐藏，任何排序方式都一样。")
                        if (groupName.contains("全部节点") ||
                            groupName.contains("所有节点")
                        ) {
                            append("\n注意：全部节点组保持配置顺序，置顶位置不生效，")
                            append("但超时不隐藏仍然生效。")
                        }
                    }
                    textSize = 14f
                    setPadding(0, 0, 0, dp(12))
                }
                layout.addView(info)

                val listLayout = LinearLayout(this@ProxyActivity).apply {
                    orientation = LinearLayout.VERTICAL
                }
                layout.addView(listLayout)

                fun rebuild() {
                    listLayout.removeAllViews()

                    fun row(proxy: Proxy, isPinned: Boolean, pinnedIndex: Int) {
                        val rowLayout = LinearLayout(this@ProxyActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply { bottomMargin = dp(4) }
                        }
                        rowLayout.addView(CheckBox(this@ProxyActivity).apply {
                            isChecked = isPinned
                            setOnCheckedChangeListener { _, checked ->
                                if (checked) {
                                    if (proxy.name !in pinned)
                                        pinned.add(proxy.name)
                                } else {
                                    pinned.remove(proxy.name)
                                }
                                rebuild()
                            }
                        })
                        rowLayout.addView(TextView(this@ProxyActivity).apply {
                            text = "${flaggedName(proxy.name)}（${nodeMetaText(proxy)}）"
                            textSize = 15f
                            layoutParams = LinearLayout.LayoutParams(
                                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                            )
                        })
                        if (isPinned) {
                            rowLayout.addView(Button(this@ProxyActivity).apply {
                                text = "↑"
                                isAllCaps = false
                                isEnabled = pinnedIndex > 0
                                setOnClickListener {
                                    val tmp = pinned[pinnedIndex - 1]
                                    pinned[pinnedIndex - 1] = pinned[pinnedIndex]
                                    pinned[pinnedIndex] = tmp
                                    rebuild()
                                }
                            })
                            rowLayout.addView(Button(this@ProxyActivity).apply {
                                text = "↓"
                                isAllCaps = false
                                isEnabled = pinnedIndex < pinned.lastIndex
                                setOnClickListener {
                                    val tmp = pinned[pinnedIndex + 1]
                                    pinned[pinnedIndex + 1] = pinned[pinnedIndex]
                                    pinned[pinnedIndex] = tmp
                                    rebuild()
                                }
                            })
                        }
                        listLayout.addView(rowLayout)
                    }

                    if (pinned.isNotEmpty()) {
                        listLayout.addView(TextView(this@ProxyActivity).apply {
                            text = "已置顶（按顺序）"
                            textSize = 14f
                            setPadding(0, dp(4), 0, dp(6))
                        })
                        pinned.forEachIndexed { i, name ->
                            byName[name]?.let { row(it, true, i) }
                        }
                    }

                    val rest = realNodes.filter { it.name !in pinned }
                    if (rest.isNotEmpty()) {
                        listLayout.addView(TextView(this@ProxyActivity).apply {
                            text = "未置顶"
                            textSize = 14f
                            setPadding(0, dp(8), 0, dp(6))
                        })
                        rest.forEach { row(it, false, -1) }
                    }
                }

                rebuild()

                AlertDialog.Builder(this@ProxyActivity)
                    .setTitle("手动置顶：$groupName")
                    .setView(ScrollView(this@ProxyActivity).apply {
                        addView(layout)
                    })
                    .setPositiveButton("保存") { _, _ ->
                        uiStore.setManualPinnedFor(
                            activeUuidRef, groupName, pinned.toList()
                        )
                        designRef?.requests?.trySend(
                            ProxyDesign.Request.Reload(index)
                        )
                    }
                    .setNeutralButton("清空置顶") { _, _ ->
                        uiStore.setManualPinnedFor(
                            activeUuidRef, groupName, emptyList()
                        )
                        designRef?.requests?.trySend(
                            ProxyDesign.Request.Reload(index)
                        )
                    }
                    .setNegativeButton("取消", null)
                    .show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                designRef?.showToast(
                    "读取节点失败：${e.javaClass.simpleName}: ${e.message}",
                    ToastDuration.Long
                )
            }
        }
    }

    // ---- Flag editor and node info ----

    private fun showFlagEditor(name: String) {
        val overrides = uiStore.flagOverridesFor(activeUuidRef)
        val manual = overrides[name]
        val detected = ProxyFlags.detect(name)
            ?: uiStore.exitGeoEntryFor(activeUuidRef, name)?.countryCode
                ?.takeIf { it.length == 2 }
        val detectedLabel = detected?.let {
            "${ProxyFlags.flagEmoji(it)} ${ProxyFlags.region(it)?.label ?: it}"
        } ?: "识别不到（长按「查看落地区域」查一次就会记住）"
        val currentLabel = when {
            manual == ProxyFlags.NONE -> "不要旗（手动）"
            manual != null ->
                "${ProxyFlags.flagEmoji(manual)} " +
                    "${ProxyFlags.region(manual)?.label ?: manual}（手动）"
            else -> "自动：$detectedLabel"
        }

        val items = mutableListOf<String>()
        val actions = mutableListOf<String?>()

        items.add("恢复自动（当前自动识别：$detectedLabel）")
        actions.add(null)
        items.add("不要旗")
        actions.add(ProxyFlags.NONE)

        for (region in ProxyFlags.REGIONS) {
            val mark = if (manual == region.code) "✓ " else ""
            items.add("$mark${region.flag} ${region.label}")
            actions.add(region.code)
        }

        showChoiceDialog(
            title = "修改国旗",
            info = "节点：$name\n当前：$currentLabel\n" +
                "手动选择优先于自动识别，按订阅保存并进 WebDAV 备份；" +
                "只改显示，真名不动。",
            items = items,
            negativeText = "取消",
        ) { which ->
            uiStore.setFlagOverrideFor(activeUuidRef, name, actions[which])
            designRef?.requests?.trySend(ProxyDesign.Request.ReloadAll)
        }
    }

    // Direct long-press entry: reuse the exact same parameter
    // loading and share-link builder as the node-info dialog.
    // The link contains credentials, so it is only built on this
    // explicit tap, copied, and never displayed or logged.
    private fun copyShareLink(name: String) {
        launch {
            try {
                val params = withContext(Dispatchers.IO) {
                    loadNodeParams(name)
                }

                if (params == null) {
                    designRef?.showToast(
                        "订阅配置里没找到这个节点的完整参数，" +
                            "无法生成分享链接",
                        ToastDuration.Long
                    )
                    return@launch
                }

                val link = ProxyConfigParser.buildShareLink(params)

                if (link == null) {
                    designRef?.showToast(
                        "这个协议暂不支持生成分享链接",
                        ToastDuration.Long
                    )
                    return@launch
                }

                val clipboard = getSystemService(
                    android.content.ClipboardManager::class.java
                )
                clipboard?.setPrimaryClip(
                    android.content.ClipData.newPlainText(
                        "分享链接（含凭据）", link
                    )
                )
                designRef?.showToast(
                    "已复制分享链接（含凭据）",
                    ToastDuration.Short
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                designRef?.showToast(
                    "复制分享链接失败：${e.javaClass.simpleName}: ${e.message}",
                    ToastDuration.Long
                )
            }
        }
    }

    // Read-only node parameters. Basic facts come from the
    // kernel; full parameters are parsed from the profile config
    // (and provider cache files) because the kernel does not
    // expose them. Sensitive values are masked; tapping a row
    // copies the original value. The share link is only built
    // when the user taps copy, and is never shown in full.
    private fun showNodeInfo(name: String) {
        launch {
            try {
                val groupNames = withClash { queryProxyGroupNames(false) }
                var proxy: Proxy? = null

                for (groupName in groupNames) {
                    val group = withClash {
                        queryProxyGroup(groupName, ProxySort.Default)
                    }
                    proxy = group.proxies.firstOrNull { it.name == name }
                    if (proxy != null)
                        break
                }

                val params = withContext(Dispatchers.IO) {
                    loadNodeParams(name)
                }
                val speed = uiStore.proxySpeedFor(activeUuidRef, name)

                val density = resources.displayMetrics.density
                fun dp(value: Int) = (value * density).toInt()

                val layout = LinearLayout(this@ProxyActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(20), dp(12), dp(20), dp(8))
                }

                fun copyToClipboard(label: String, value: String) {
                    val clipboard = getSystemService(
                        android.content.ClipboardManager::class.java
                    )
                    clipboard?.setPrimaryClip(
                        android.content.ClipData.newPlainText(label, value)
                    )
                    designRef?.let { design ->
                        launch {
                            design.showToast("已复制$label", ToastDuration.Short)
                        }
                    }
                }

                fun row(label: String, value: String, sensitive: Boolean = false) {
                    val shown = if (sensitive) "••••••••（点开复制）" else value
                    layout.addView(TextView(this@ProxyActivity).apply {
                        text = "$label：$shown"
                        textSize = 15f
                        setPadding(0, dp(6), 0, dp(6))
                        setOnClickListener { copyToClipboard(label, value) }
                    })
                }

                row("名称", flaggedName(name))
                if (proxy != null) {
                    row("协议", proxy.type)
                    row(
                        "延迟",
                        when {
                            !proxy.tested -> "未测"
                            proxy.delay >= 65535 -> "超时"
                            else -> "${proxy.delay} ms"
                        }
                    )
                    if (proxy.dialerProxy.isNotEmpty())
                        row("前置", proxy.dialerProxy)
                    if (proxy.providerName.isNotEmpty())
                        row("来源", "订阅源 ${proxy.providerName}")
                }
                if (speed != null) {
                    row(
                        "真实速度",
                        String.format(Locale.US, "%.2f MB/s", speed.mbps)
                    )
                }
                // Landing region: cached result stays visible;
                // the button queries through the node itself and
                // updates the row (and the flag cache) in place.
                val landingView = TextView(this@ProxyActivity).apply {
                    textSize = 15f
                    setPadding(0, dp(6), 0, dp(6))
                }
                fun showLanding(entry: ExitGeoEntry?) {
                    landingView.text = if (entry == null) {
                        "落地：还没查过"
                    } else {
                        "落地：${exitGeoSummary(entry)}"
                    }
                    landingView.setTextColor(
                        exitGeoColor(entry?.cleanliness)
                    )
                }
                showLanding(
                    uiStore.exitGeoEntryFor(activeUuidRef, name)
                )
                layout.addView(landingView)
                layout.addView(Button(this@ProxyActivity).apply {
                    text = "查询落地区域"
                    isAllCaps = false
                    setOnClickListener {
                        isEnabled = false
                        text = "查询中…（经这个节点查，约几秒）"
                        launch {
                            val result = queryExitGeoAndCache(name)
                            isEnabled = true
                            text = "查询落地区域"
                            if (result != null && result.succeeded) {
                                showLanding(
                                    uiStore.exitGeoEntryFor(
                                        activeUuidRef, name
                                    )
                                )
                                designRef?.requests?.trySend(
                                    ProxyDesign.Request.ReloadAll
                                )
                            } else {
                                designRef?.showToast(
                                    "落地查询失败：" +
                                        exitGeoErrorText(result),
                                    ToastDuration.Long
                                )
                            }
                        }
                    }
                })

                if (params == null) {
                    layout.addView(TextView(this@ProxyActivity).apply {
                        text = "\n订阅配置里没找到这个节点的完整参数" +
                            "（可能是订阅源节点且缓存文件里也没有），" +
                            "上面是能拿到的信息。"
                        textSize = 14f
                        setPadding(0, dp(8), 0, dp(8))
                    })
                } else {
                    layout.addView(TextView(this@ProxyActivity).apply {
                        text = "\n完整参数（点任意一行复制，敏感字段已打码）："
                        textSize = 14f
                        setPadding(0, dp(8), 0, dp(4))
                    })

                    val priority = listOf(
                        "name", "type", "server", "port", "cipher",
                        "network", "tls", "sni", "servername", "udp",
                    )
                    val orderedKeys = params.keys.sortedWith(
                        compareBy<String> {
                            priority.indexOf(it).takeIf { i -> i >= 0 }
                                ?: Int.MAX_VALUE
                        }.thenBy { it }
                    )

                    for (key in orderedKeys) {
                        val value = params[key].orEmpty()

                        if (value.isEmpty())
                            continue

                        row(
                            key, value,
                            sensitive = ProxyConfigParser.isSensitive(key)
                        )
                    }
                }

                val dialog = AlertDialog.Builder(this@ProxyActivity)
                    .setTitle("节点信息")
                    .setView(ScrollView(this@ProxyActivity).apply {
                        addView(layout)
                    })
                    .setNegativeButton("关闭", null)
                    .create()

                if (params != null) {
                    dialog.setButton(
                        AlertDialog.BUTTON_POSITIVE, "复制分享链接"
                    ) { _, _ ->
                        val link = ProxyConfigParser.buildShareLink(params)

                        if (link == null) {
                            designRef?.let { design ->
                                launch {
                                    design.showToast(
                                        "这个协议暂不支持生成分享链接",
                                        ToastDuration.Long
                                    )
                                }
                            }
                        } else {
                            copyToClipboard("分享链接（含凭据）", link)
                        }
                    }
                    dialog.setButton(
                        AlertDialog.BUTTON_NEUTRAL, "修改国旗"
                    ) { _, _ ->
                        showFlagEditor(name)
                    }
                }

                dialog.show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                designRef?.showToast(
                    "读取节点信息失败：${e.javaClass.simpleName}: ${e.message}",
                    ToastDuration.Long
                )
            }
        }
    }

    // Full parameters from files/imported/<uuid>/config.yaml,
    // falling back to provider cache files under the same profile
    // directory. File IO on the activity scope is small (one
    // config read); provider files are capped to avoid scanning
    // something huge.
    private fun loadNodeParams(name: String): Map<String, String>? {
        val uuid = activeUuidRef ?: return null
        val profileDir = File(filesDir, "imported/$uuid")

        val config = File(profileDir, "config.yaml")
        if (config.exists()) {
            ProxyConfigParser.parseProxyParams(config.readText(), name)
                ?.let { return it }
        }

        val providersDir = File(profileDir, "providers")
        if (providersDir.isDirectory) {
            val files = providersDir.walkTopDown()
                .filter { it.isFile && it.length() in 1..5_000_000 }
                .take(50)

            for (file in files) {
                val text = runCatching { file.readText() }.getOrNull()
                    ?: continue

                ProxyConfigParser.parseProxyParams(text, name)
                    ?.let { return it }
            }
        }

        return null
    }

    // ---- Exit-IP (landing region) lookup ----

    // Queries through the node itself in the kernel (independent
    // dials, selected node untouched) and caches a successful
    // result in UiStore under the current profile. Returns null
    // only on a transport-level failure.
    private suspend fun queryExitGeoAndCache(name: String): ExitGeo? {
        // Capture before the query: switching profiles mid-lookup
        // must not cache this result under the new profile.
        val profileUuid = activeUuidRef
        val result = try {
            withClash { queryExitGeo(name) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return null
        }

        if (result.succeeded) {
            uiStore.recordExitGeo(
                profileUuid, name,
                ExitGeoEntry(
                    countryCode = result.countryCode,
                    country = result.country,
                    city = result.city,
                    isp = result.isp,
                    timezone = result.timezone,
                    ip = result.ip,
                    cleanliness = result.cleanliness,
                    cleanDetail = result.cleanDetail,
                    voteDetail = result.voteDetail,
                    checkedAt = result.checkedAt,
                )
            )
        }

        return result
    }

    private fun exitGeoErrorText(result: ExitGeo?): String = when {
        result == null -> "和内核通信失败"
        result.errorCode == "not_found" -> "当前配置里找不到这个节点"
        result.errorCode == "unsupported" -> "这个节点不能拨号出去"
        result.errorCode == "all_failed" ->
            "几家查询源都连不上（节点可能不通）：${result.errorMessage}"
        else -> result.errorMessage.ifEmpty { result.errorCode }
    }

    private fun exitGeoCleanLabel(cleanliness: String?): String =
        when (cleanliness) {
            "clean" -> "干净"
            "fair" -> "一般"
            "dirty" -> "不干净"
            else -> "未知"
        }

    private fun exitGeoColor(cleanliness: String?): Int = when (cleanliness) {
        "clean" -> Color.rgb(46, 125, 50)
        "fair" -> Color.rgb(239, 108, 0)
        "dirty" -> Color.rgb(198, 40, 40)
        else -> Color.GRAY
    }

    private fun exitGeoSummary(entry: ExitGeoEntry): String {
        val flag = ProxyFlags.flagEmoji(entry.countryCode)
        val place = listOf(entry.country, entry.city)
            .filter { it.isNotEmpty() }.distinct()
            .joinToString(" · ")
        val parts = mutableListOf<String>()

        if (place.isNotEmpty())
            parts.add("$flag $place".trim())
        if (entry.ip.isNotEmpty())
            parts.add(entry.ip)
        parts.add(exitGeoCleanLabel(entry.cleanliness))

        return parts.joinToString(" · ")
    }

    // Long-press entry: fresh lookup with a progress dialog, then
    // flag + country/city/ISP/timezone/exit IP, cleanliness in
    // color with its voting basis. A failed lookup falls back to
    // the cached result when there is one.
    private fun showExitGeo(name: String) {
        val progress = AlertDialog.Builder(this)
            .setTitle("查看落地区域")
            .setMessage("正在经「$name」查询出口…\n" +
                "几家查询源并行查，约几秒，不会切换当前节点。")
            .setNegativeButton("取消", null)
            .create()
        progress.show()

        launch {
            val result = queryExitGeoAndCache(name)

            if (!progress.isShowing)
                return@launch
            progress.dismiss()

            val cached = uiStore.exitGeoEntryFor(activeUuidRef, name)
            val density = resources.displayMetrics.density
            fun dp(value: Int) = (value * density).toInt()

            val layout = LinearLayout(this@ProxyActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(12), dp(24), dp(8))
            }

            fun line(text: String, size: Float = 15f, color: Int? = null) {
                layout.addView(TextView(this@ProxyActivity).apply {
                    this.text = text
                    textSize = size
                    setPadding(0, dp(4), 0, dp(4))
                    if (color != null)
                        setTextColor(color)
                })
            }

            if (result == null || !result.succeeded) {
                line("查询失败：${exitGeoErrorText(result)}")
                if (cached != null) {
                    line(
                        "下面是上次查到的结果：",
                        color = Color.GRAY,
                    )
                }
            }

            val entry = cached

            if (entry != null) {
                val flag = ProxyFlags.flagEmoji(entry.countryCode)
                val place = listOf(entry.country, entry.city)
                    .filter { it.isNotEmpty() }.distinct()
                    .joinToString(" · ")

                line("$flag $place".trim(), size = 20f)
                if (entry.ip.isNotEmpty())
                    line("出口 IP：${entry.ip}")
                if (entry.isp.isNotEmpty())
                    line("运营商：${entry.isp}")
                if (entry.timezone.isNotEmpty())
                    line("时区：${entry.timezone}")
                line(
                    "干净程度：${exitGeoCleanLabel(entry.cleanliness)}",
                    size = 17f,
                    color = exitGeoColor(entry.cleanliness),
                )
                if (entry.cleanDetail.isNotEmpty())
                    line("依据：${entry.cleanDetail}", color = Color.GRAY)
                if (entry.voteDetail.isNotEmpty())
                    line("国家投票：${entry.voteDetail}", color = Color.GRAY)
                if (result != null && result.succeeded) {
                    line(
                        "查询源返回 ${result.sourcesOk}/${result.sourcesTotal} 家" +
                            if (result.connectionType.isNotEmpty()) {
                                "，主查连接类型 ${result.connectionType}"
                            } else {
                                ""
                            },
                        color = Color.GRAY,
                    )
                }
            }

            AlertDialog.Builder(this@ProxyActivity)
                .setTitle("落地区域")
                .setView(ScrollView(this@ProxyActivity).apply {
                    addView(layout)
                })
                .setPositiveButton("关闭", null)
                .show()

            if (result != null && result.succeeded) {
                // Flag may have been filled in by this lookup.
                designRef?.requests?.trySend(
                    ProxyDesign.Request.ReloadAll
                )
            }
        }
    }

    // Automatic flag fill-in: nodes whose name says nothing are
    // looked up one at a time (concurrency 1), pausing while a
    // delay or speed test runs, and a failure is not retried this
    // session. Successes land in UiStore and the list reloads so
    // the flag appears; manual flag choices are never candidates
    // (filtered by the caller), so they are never overwritten.
    private fun scheduleExitGeoFlagLookup(names: List<String>) {
        val fresh = names.filter {
            it !in exitGeoQueued && it !in exitGeoFailed
        }

        if (fresh.isEmpty())
            return

        exitGeoQueued.addAll(fresh)

        if (exitGeoJob?.isActive == true)
            return

        exitGeoJob = launch {
            try {
                while (exitGeoQueued.isNotEmpty()) {
                    // Mutual exclusion with delay/speed tests.
                    while (delayTestingCount > 0 ||
                        speedRun?.finished == false
                    ) {
                        delay(1000)
                    }

                    val name = exitGeoQueued.first()
                    exitGeoQueued.remove(name)

                    // Profile may have switched while queued;
                    // the cache is keyed by profile, and a stale
                    // name simply fails lookup and is dropped.
                    val result = queryExitGeoAndCache(name)

                    if (result != null && result.succeeded) {
                        designRef?.requests?.trySend(
                            ProxyDesign.Request.ReloadAll
                        )
                    } else {
                        exitGeoFailed.add(name)
                    }
                }
            } catch (e: CancellationException) {
                exitGeoQueued.clear()
                throw e
            }
        }
    }

    // ---- Real speed test ----

    private fun showSpeedTestSourceDialog() {
        val current = SpeedTestSource.fromId(uiStore.proxySpeedTestSource)
        val items = SpeedTestSource.values().map { source ->
            val mark = if (source == current) "✓ " else ""
            "$mark${source.label}（${source.note}）"
        }

        showChoiceDialog(
            title = "测速源选择",
            info = "真实下载测速用的文件来源。CF 节点测 CacheFly / Hetzner / " +
                "Cloudflare 经常握手失败，推荐 Google 或 Firefox；" +
                "测失败会自动换一个源重试一次。",
            items = items,
            negativeText = "取消",
        ) { which ->
            val source = SpeedTestSource.values()[which]
            uiStore.proxySpeedTestSource = source.id
            designRef?.let { design ->
                launch {
                    design.showToast(
                        "测速源已设为 ${source.label}",
                        ToastDuration.Short
                    )
                }
            }
        }
    }

    private fun showSpeedTestDurationDialog() {
        val options = listOf(5, 8, 12, 20)
        val current = uiStore.proxySpeedTestDurationSecFor(activeUuidRef)
        val profileLabel = activeNameRef?.takeIf { it.isNotEmpty() }
            ?.let { "（订阅：$it）" } ?: "（本订阅）"
        val items = options.map { sec ->
            val mark = if (sec == current) "✓ " else ""
            "$mark$sec 秒"
        }

        showChoiceDialog(
            title = "测速时长$profileLabel",
            info = "每个节点下载这么久取峰值速度。时间越长越准，" +
                "流量也越多；家宽/流量紧的订阅建议选短一点。",
            items = items,
            negativeText = "取消",
        ) { which ->
            uiStore.setProxySpeedTestDurationSecFor(
                activeUuidRef, options[which]
            )
            designRef?.let { design ->
                launch {
                    design.showToast(
                        "测速时长已设为 ${options[which]} 秒",
                        ToastDuration.Short
                    )
                }
            }
        }
    }

    private fun startSpeedTestSingle(name: String) {
        val design = designRef ?: return

        if (speedRun?.finished == false) {
            showSpeedProgressDialog()
            return
        }

        val index = design.currentPageIndex
        val groupName = groupNamesRef.getOrNull(index) ?: ""

        runSpeedTests(index, groupName, listOf(name), single = true)
    }

    // Batch: current group, only delay-alive real nodes, nested
    // sub-groups expanded to leaf nodes and de-duplicated,
    // built-ins skipped. Confirms node count and rough traffic
    // before starting.
    private fun startSpeedTestBatch(onlyMissing: Boolean) {
        val design = designRef ?: return

        if (speedRun?.finished == false) {
            showSpeedProgressDialog()
            return
        }

        val index = design.currentPageIndex
        val groupName = groupNamesRef.getOrNull(index) ?: return

        launch {
            try {
                val candidates = collectSpeedCandidates(groupName)
                val speedCache = uiStore.proxySpeedCacheFor(activeUuidRef)
                val targets = if (onlyMissing) {
                    candidates.filter { it !in speedCache }
                } else {
                    candidates
                }

                if (targets.isEmpty()) {
                    design.showToast(
                        if (onlyMissing) {
                            "没有需要测的节点（延迟通的节点都有速度结果了）"
                        } else {
                            "这个组没有延迟通的真节点可测，先测一下延迟"
                        },
                        ToastDuration.Long
                    )
                    return@launch
                }

                val source = SpeedTestSource.fromId(uiStore.proxySpeedTestSource)
                val duration = uiStore.proxySpeedTestDurationSecFor(activeUuidRef)
                // Rough traffic estimate at an assumed average
                // 5 MB/s; fast nodes use more, slow ones less, and
                // a failed node retries once on the fallback source.
                val estimateMb = targets.size * duration * 5
                val estimateText = if (estimateMb >= 1024) {
                    String.format(Locale.US, "约 %.1f GB", estimateMb / 1024.0)
                } else {
                    "约 $estimateMb MB"
                }

                AlertDialog.Builder(this@ProxyActivity)
                    .setTitle("真实速度测速")
                    .setMessage(
                        "组：$groupName\n" +
                            "节点：${targets.size} 个（只测延迟通的真节点，" +
                            "子分组已展开去重）\n" +
                            "测速源：${source.label}（${source.note}）\n" +
                            "每节点：$duration 秒，逐个测不并发\n" +
                            "预计流量：$estimateText" +
                            "（按平均 5 MB/s 估算，实际看节点速度）\n" +
                            "预计耗时：约 ${targets.size * duration} 秒" +
                            "（失败换源重试会更久）"
                    )
                    .setPositiveButton("开始测速") { _, _ ->
                        runSpeedTests(index, groupName, targets, single = false)
                    }
                    .setNegativeButton("取消", null)
                    .show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                design.showToast(
                    "准备测速失败：${e.javaClass.simpleName}: ${e.message}",
                    ToastDuration.Long
                )
            }
        }
    }

    private suspend fun collectSpeedCandidates(groupName: String): List<String> {
        val result = mutableListOf<String>()
        val seenNodes = mutableSetOf<String>()
        val seenGroups = mutableSetOf<String>()

        suspend fun walk(name: String) {
            if (!seenGroups.add(name))
                return

            val group = withClash {
                queryProxyGroup(name, ProxySort.Default)
            }

            for (proxy in mergeDelayCacheMember(group.proxies)) {
                when {
                    proxy.isGroup -> walk(proxy.name)
                    proxy.keepsPosition() -> Unit
                    // Only delay-alive real nodes: a node that
                    // cannot even answer the delay test would just
                    // burn the whole download window failing.
                    proxy.tested && proxy.delay < 65535 -> {
                        if (seenNodes.add(proxy.name))
                            result.add(proxy.name)
                    }
                }
            }
        }

        walk(groupName)

        return result
    }

    private fun runSpeedTests(
        index: Int,
        groupName: String,
        targets: List<String>,
        single: Boolean,
    ) {
        val design = designRef ?: return
        val run = SpeedRun(index, groupName, activeUuidRef, targets.size, single)
        val source = SpeedTestSource.fromId(uiStore.proxySpeedTestSource)
        val duration = uiStore.proxySpeedTestDurationSecFor(activeUuidRef)

        speedRun = run
        design.setSpeedTesting(true)
        freezeOrder(index, "speed")
        showSpeedProgressDialog()

        speedJob = launch {
            try {
                for (name in targets) {
                    if (!clashRunning) {
                        run.note = "Clash 已停止，测速取消"
                        run.cancelled = true
                        break
                    }

                    run.currentName = name
                    run.currentMbps = 0.0
                    run.peakMbps = 0.0
                    run.note = ""
                    updateSpeedDialog()

                    val outcome = runSpeedTestWithFallback(
                        name, source, duration,
                        onProgress = { state ->
                            run.currentMbps = state.currentMBps
                            run.peakMbps = state.peakMBps
                            updateSpeedDialog()
                        },
                        onFallback = { from, to ->
                            run.note = "${from.label} 失败，换 ${to.label} 重试…"
                            updateSpeedDialog()
                        }
                    )

                    if (!clashRunning) {
                        run.note = "Clash 已停止，测速取消"
                        run.cancelled = true
                        break
                    }

                    run.done++

                    if (outcome.state.succeeded) {
                        run.success++
                        run.results.add(name to outcome.state.peakMBps)
                        speedFailures.remove(name)
                        uiStore.recordProxySpeed(
                            run.profileUuid, name, outcome.state.peakMBps
                        )
                    } else {
                        val reason = speedTestErrorText(outcome.state)
                        run.failures.add(name to reason)
                        speedFailures[name] = reason
                    }

                    // Show each finished node's speed on its card
                    // right away, in configured order so the list
                    // does not jump around mid-batch.
                    design.requests.trySend(
                        ProxyDesign.Request.Reload(index, ProxySortMode.Default)
                    )
                    updateSpeedDialog()
                }
            } catch (e: CancellationException) {
                // Stop button / profile switch / leaving the page.
                // The in-flight node records nothing; finished
                // nodes keep their results.
                run.cancelled = true
            } catch (e: Throwable) {
                run.note = "测速出错：${e.javaClass.simpleName}: ${e.message}"
            } finally {
                run.finished = true
                unfreezeOrder(index, "speed")
                design.setSpeedTesting(false)
                design.requests.trySend(ProxyDesign.Request.Reload(index))
                updateSpeedDialog()

                if (speedDialog?.isShowing != true) {
                    // NonCancellable: after a stop/profile-switch
                    // cancellation a plain suspend call here would
                    // throw before the toast ever shows.
                    withContext(NonCancellable) {
                        design.showToast(
                            speedSummaryText(run), ToastDuration.Long
                        )
                    }
                }

                if (!run.cancelled)
                    evaluateCombined(index)
            }
        }
    }

    private fun speedSummaryText(run: SpeedRun): String {
        val head = when {
            run.cancelled -> "速度测速已停止"
            run.single && run.success == 1 -> "测速完成"
            else -> "速度测速完成"
        }
        val counts = "成功 ${run.success} 个，失败 ${run.failures.size} 个" +
            if (run.done < run.total) "，未测 ${run.total - run.done} 个" else ""

        return "$head：$counts"
    }

    // Progress dialog: current node, x/y, live speed, and a plain
    // stop button at the top right. Closing the dialog
    // (or swipe-back) leaves the test running in background; the
    // menu entry reopens this dialog.
    private fun showSpeedProgressDialog() {
        val run = speedRun ?: return

        if (speedDialog?.isShowing == true) {
            updateSpeedDialog()
            return
        }

        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val stopButton = Button(this).apply {
            text = "停止"
            textSize = 14f
            isAllCaps = false
            minHeight = dp(36)
            setPadding(dp(18), dp(4), dp(18), dp(4))
            setOnClickListener {
                // Immediate feedback; the download itself is
                // cancelled through the coroutine, which cancels
                // the kernel download even mid-read.
                run.stopping = true
                text = "正在停止…"
                isEnabled = false
                updateSpeedDialog()
                speedJob?.cancel()
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@ProxyActivity).apply {
                text = if (run.single) "真实速度测速" else "真实速度测速：${run.groupName}"
                textSize = 18f
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            })
            addView(stopButton)
        }

        val body = TextView(this).apply {
            textSize = 15f
            setPadding(0, dp(12), 0, 0)
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(8))
            addView(header)
            addView(body)
        }

        speedDialogText = body
        speedDialogStop = stopButton

        val dialog = AlertDialog.Builder(this)
            .setView(ScrollView(this).apply { addView(layout) })
            .setNegativeButton("关闭", null)
            .create()

        dialog.setOnDismissListener {
            if (speedDialog === dialog) {
                speedDialog = null
                speedDialogText = null
                speedDialogStop = null
            }
        }

        speedDialog = dialog
        dialog.show()
        updateSpeedDialog()
    }

    private fun updateSpeedDialog() {
        val run = speedRun ?: return
        val body = speedDialogText ?: return

        runOnUiThread {
            if (speedDialogText !== body)
                return@runOnUiThread

            speedDialogStop?.visibility =
                if (run.finished) android.view.View.GONE
                else android.view.View.VISIBLE

            body.text = if (!run.finished) {
                buildString {
                    append("正在测：${run.currentName}\n")
                    append("进度：${run.done}/${run.total}")
                    append("（成功 ${run.success}，失败 ${run.failures.size}）\n")
                    append(
                        String.format(
                            Locale.US,
                            "实时速度：%.2f MB/s（峰值 %.2f MB/s）",
                            run.currentMbps, run.peakMbps
                        )
                    )
                    if (run.note.isNotEmpty())
                        append("\n${run.note}")
                    if (run.stopping)
                        append("\n正在停止…")
                    append("\n\n关掉这个弹窗测速会在后台继续，")
                    append("菜单里点「速度测速中…」可以再打开。")
                }
            } else {
                buildString {
                    append(speedSummaryText(run))
                    if (run.note.isNotEmpty())
                        append("\n${run.note}")
                    if (run.results.isNotEmpty()) {
                        append("\n\n本轮结果（快到慢）：")
                        run.results
                            .sortedByDescending { it.second }
                            .forEach { (name, mbps) ->
                                append(
                                    String.format(
                                        Locale.US,
                                        "\n· %s：%.2f MB/s",
                                        name, mbps
                                    )
                                )
                            }
                    }
                    if (run.failures.isNotEmpty()) {
                        append("\n\n失败：")
                        run.failures.forEach { (name, reason) ->
                            append("\n· $name：$reason")
                        }
                    }
                    if (run.results.isEmpty() && run.failures.isEmpty())
                        append("\n\n本轮没有测完的节点。")
                    append("\n\n取消或失败的节点保留原来的速度结果。")
                }
            }
        }
    }

    // Card speed labels for one group: stored result colored by
    // ratio to the group's fastest, faded when older than 7 days,
    // em dash for a session failure with no stored result.
    private fun buildSpeedDisplays(
        proxies: List<Proxy>,
        speedCache: Map<String, SpeedCacheEntry>,
    ): Map<String, SpeedDisplay> {
        val real = proxies.filter { !it.keepsPosition() }
        val fastest = real.mapNotNull { speedCache[it.name]?.mbps }
            .maxOrNull() ?: 0.0
        val now = System.currentTimeMillis()
        val result = mutableMapOf<String, SpeedDisplay>()

        for (proxy in real) {
            val entry = speedCache[proxy.name]

            if (entry == null) {
                if (proxy.name in speedFailures) {
                    result[proxy.name] = SpeedDisplay(
                        text = "—",
                        color = Color.rgb(0x9E, 0x9E, 0x9E),
                    )
                }
                continue
            }

            val ratio = if (fastest > 0) entry.mbps / fastest else 0.0
            val color = when {
                ratio >= 0.7 -> Color.rgb(0x43, 0xA0, 0x47)
                ratio >= 0.4 -> Color.rgb(0xC0, 0xCA, 0x33)
                ratio >= 0.2 -> Color.rgb(0xFB, 0x8C, 0x00)
                else -> Color.rgb(0xE5, 0x39, 0x35)
            }
            val stale = now - entry.lastTestAt > ProxyRanking.SPEED_FRESH_MS
            val text = when {
                entry.mbps >= 100 ->
                    String.format(Locale.US, "%.0f MB/s", entry.mbps)
                entry.mbps >= 10 ->
                    String.format(Locale.US, "%.1f MB/s", entry.mbps)
                else ->
                    String.format(Locale.US, "%.2f MB/s", entry.mbps)
            }

            result[proxy.name] = SpeedDisplay(
                text = text,
                color = color,
                alpha = if (stale) 110 else 255,
            )
        }

        return result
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
                val typeByGroup = mutableMapOf<String, String>()
                val proxiesByName = mutableMapOf<String, Proxy>()

                for (groupName in groupNames) {
                    val group = withClash {
                        queryProxyGroup(groupName, ProxySort.Default)
                    }
                    members[groupName] = group.proxies.map { it.name }
                    nowByGroup[groupName] = group.now
                    typeByGroup[groupName] = group.type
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

                // Meta of a group row is its current leaf node's
                // shared delay/speed, same as the sub-group card.
                fun leafProxyOf(groupName: String): Proxy? {
                    var leaf = nowByGroup[groupName].orEmpty()
                    val seen = mutableSetOf<String>()

                    while (leaf in groupSet && seen.add(leaf)) {
                        leaf = nowByGroup[leaf].orEmpty()
                    }

                    return proxiesByName[leaf]
                }

                val groupItems = groupCandidates.map { groupName ->
                    val mark = if (groupName == current) "✓ " else ""
                    val now = nowByGroup[groupName].orEmpty()
                    val leaf = leafProxyOf(groupName)
                    val meta = if (leaf != null) {
                        "（${nodeMetaText(leaf)} · ${typeByGroup[groupName] ?: ""}）"
                    } else {
                        ""
                    }
                    val label = if (now.isEmpty()) {
                        "$mark$groupName$meta"
                    } else {
                        "$mark$groupName（当前：${flaggedName(now)}）$meta"
                    }
                    DialerChoice(label, groupName)
                }
                val nodeItems = nodeCandidates.map { proxy ->
                    val mark = if (proxy.name == current) "✓ " else ""
                    DialerChoice(
                        "$mark${flaggedName(proxy.name)}（${nodeMetaText(proxy)}）",
                        proxy.name,
                    )
                }

                val info = buildString {
                    append("节点：${flaggedName(node)}\n")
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
                    onSpeedTest = { startSpeedTestSingle(node) },
                    onCopyShareLink = { copyShareLink(node) },
                    onNodeInfo = { showNodeInfo(node) },
                    onEditFlag = { showFlagEditor(node) },
                    onExitGeo = { showExitGeo(node) },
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
                // Config reload cleared kernel fixed state;
                // restore manual pins.
                replayPinnedProxies()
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
        onSpeedTest: () -> Unit,
        onCopyShareLink: () -> Unit,
        onNodeInfo: () -> Unit,
        onEditFlag: () -> Unit,
        onExitGeo: () -> Unit,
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

            // Per-node entries merged into this one long-press
            // menu, always on top (no new gesture, no stacked
            // dialogs): real speed test, node info, landing
            // region, flag edit, and direct share-link copy.
            fun topButton(label: String, action: () -> Unit) =
                Button(this).apply {
                    text = label
                    textSize = 15f
                    isAllCaps = false
                    // Fixed equal height, single line: a wrapping
                    // label must not make its button (or its row
                    // mate) taller than the others.
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER
                    minHeight = 0
                    minimumHeight = 0
                    setPadding(dp(8), 0, dp(8), 0)
                    layoutParams = LinearLayout.LayoutParams(
                        0, dp(52), 1f
                    )
                    setOnClickListener {
                        dialog.dismiss()
                        action()
                    }
                }

            fun topRow(
                first: Pair<String, () -> Unit>,
                second: Pair<String, () -> Unit>,
            ) = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) }
                addView(topButton(first.first, first.second).apply {
                    (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
                })
                addView(topButton(second.first, second.second))
            }

            // Fifth entry spans the full row width so its edges
            // align with the two-column rows above; topButton
            // keeps the same fixed 52dp height for all five.
            fun topFullRow(item: Pair<String, () -> Unit>) =
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(8) }
                    addView(topButton(item.first, item.second))
                }

            listLayout.addView(topRow(
                "测真实速度" to onSpeedTest,
                "查看节点具体信息" to onNodeInfo,
            ))
            listLayout.addView(topRow(
                "查看落地区域" to onExitGeo,
                "修改国旗" to onEditFlag,
            ))
            listLayout.addView(topFullRow(
                "复制分享链接" to onCopyShareLink,
            ))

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

// Nested groups and built-in pseudo proxies (DIRECT / REJECT / PASS
// etc.) are not real nodes: they keep their configured positions
// during sorting and are never hidden by the hide-timeout filter
// (REJECT would always look timed out).
private fun Proxy.keepsPosition(): Boolean = isGroup || type in setOf(
    "Direct", "Reject", "RejectDrop", "Compatible",
    "Pass", "PassRule", "Rematch", "Dns",
)

private fun Proxy.toRankNode(
    speedCache: Map<String, SpeedCacheEntry>
): RankNode {
    val speed = speedCache[name]

    return RankNode(
        name = name,
        delay = delay,
        tested = tested,
        speedMbps = speed?.mbps,
        speedAt = speed?.lastTestAt ?: 0,
    )
}

// Sorts real proxies by [mode] within the slots they already
// occupy, leaving nested groups and built-ins at their configured
// positions. Manual top-pins are the one exception in every
// sort mode: they form a segment at the very front in list
// order, fixed there whatever the mode, and the rest slot-sorts
// behind them (combined for PinnedCombined).
private fun sortKeepingGroups(
    proxies: List<Proxy>,
    mode: ProxySortMode,
    pinned: List<String>,
    speedCache: Map<String, SpeedCacheEntry>,
): List<Proxy> {
    val now = System.currentTimeMillis()

    if (pinned.isNotEmpty()) {
        val byName = proxies.associateBy { it.name }
        val pinnedProxies = pinned.mapNotNull { byName[it] }
            .filter { !it.keepsPosition() }
        val pinnedNames = pinnedProxies.map { it.name }.toSet()
        val rest = proxies.filter { it.name !in pinnedNames }

        val restMode = if (mode == ProxySortMode.PinnedCombined) {
            ProxySortMode.Combined
        } else {
            mode
        }

        return pinnedProxies + sortKeepingGroups(
            rest, restMode, emptyList(), speedCache
        )
    }

    val real = proxies.filter { !it.keepsPosition() }
    val orderedNames = ProxyRanking.sortNodes(
        mode, real.map { it.toRankNode(speedCache) }, pinned, now
    ).map { it.name }
    val byName = real.associateBy { it.name }
    var next = 0

    return proxies.map { proxy ->
        if (proxy.keepsPosition()) {
            proxy
        } else {
            byName[orderedNames[next++]] ?: proxy
        }
    }
}
