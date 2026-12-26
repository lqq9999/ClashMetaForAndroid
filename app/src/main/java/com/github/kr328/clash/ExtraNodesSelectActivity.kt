package com.github.kr328.clash

import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.common.util.uuid
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.ConfigurationOverride
import com.github.kr328.clash.core.model.Proxy
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.util.ExtraNodesLogic
import com.github.kr328.clash.util.ExtraNodesStore
import com.github.kr328.clash.util.SimplePageDesign
import com.github.kr328.clash.util.UiBuilder
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import org.json.JSONObject

// Include page for one profile: tick which extra nodes (local
// nodes / pure-node subscriptions) join this profile. Ticks are
// stored in the persist override include map and patched back,
// which reloads the config; the Go processor injects the ticked
// nodes plus an 额外节点 group at the chosen position.
//
// Delay testing on open only ever tests nodes that are already
// ticked and already injected into the running config (this
// profile is the active one): the extra group is health-checked
// as-is. The include list is never temporarily rewritten for
// testing, so nothing can be left behind. Unticked nodes and
// non-active profiles only show the cached delay.
class ExtraNodesSelectActivity : BaseActivity<SimplePageDesign>() {
    private lateinit var ui: UiBuilder
    private lateinit var page: SimplePageDesign
    private lateinit var testButton: Button
    private lateinit var positionSpinner: Spinner

    private var profileUuid: String = ""
    private var profileName: String = ""

    private var sources: List<ExtraNodesStore.Source> = emptyList()
    private val checkedKeys = mutableSetOf<String>()
    private var position: String = "last"
    private var searchQuery: String = ""

    private var isActiveProfile: Boolean = false
    private var activeProfileName: String? = null
    private var groupNames: List<String> = emptyList()
    private var extraGroupName: String? = null
    // Kernel delay by stored node name, from the extra group.
    private var kernelDelays: Map<String, Proxy> = emptyMap()
    private var delayCache: Map<String, com.github.kr328.clash.design.store.UiStore.DelayCacheEntry> =
        emptyMap()
    private var testing: Boolean = false
    private var loadedOnce: Boolean = false
    private var seenFirstStart: Boolean = false

    private val collapsed = mutableMapOf<String, Boolean>()
    private val sourceBodies = mutableMapOf<String, LinearLayout>()
    private val sourceTitles = mutableMapOf<String, TextView>()
    private val delayLabels = mutableMapOf<String, TextView>()
    private val nodeCheckBoxes = mutableMapOf<String, CheckBox>()

    private var saveJob: Job? = null
    private var savePending: Boolean = false
    private var positionOptions: List<Pair<String, String>> = emptyList()

    override suspend fun main() {
        profileUuid = intent.uuid?.toString() ?: return finish()
        profileName = intent.getStringExtra(Intents.EXTRA_NAME) ?: "订阅"

        ui = UiBuilder(this)
        page = SimplePageDesign(
            this,
            title = "包含额外节点",
            subtitle = "订阅「$profileName」：勾选的节点会加入这个订阅，" +
                "进「额外节点」组，也会按地区组过滤规则加入对应组。" +
                "勾选自动保存并重载配置。",
        )

        val positionRow = ui.row()
        positionRow.addView(ui.label("额外节点组位置：", 14f))
        positionSpinner = Spinner(this)
        positionRow.addView(positionSpinner, ui.weighted())
        page.controls.addView(positionRow)

        val searchInput = EditText(this).apply {
            hint = "搜索节点名或类型"
            setSingleLine(true)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?, start: Int, count: Int, after: Int,
                ) = Unit

                override fun onTextChanged(
                    s: CharSequence?, start: Int, before: Int, count: Int,
                ) = Unit

                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString()?.trim().orEmpty()
                    rebuild()
                }
            })
        }
        page.controls.addView(searchInput)

        testButton = ui.button("测已勾选节点的延迟") { startDelayTest() }
        page.controls.addView(testButton)

        setContentDesign(page)
        page.setStatus("正在读取…")

        loadAndRender(autoTest = true)

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    if (it == Event.ActivityStart) {
                        if (!seenFirstStart) {
                            seenFirstStart = true
                        } else if (loadedOnce && !testing) {
                            loadAndRender(autoTest = false)
                        }
                    }
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        // Never lose a tick to the debounce when leaving the page.
        if (savePending) {
            saveJob?.cancel()
            saveIncludeNow()
        }
    }

    // ---- data ----

    private fun launchSafe(action: suspend () -> Unit) {
        launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                page.setStatus(
                    "操作失败：${e.javaClass.simpleName}: ${e.message ?: "无详细信息"}"
                )
            }
        }
    }

    private fun loadAndRender(autoTest: Boolean) {
        launchSafe {
            loadData()
            setupPositionSpinner()
            rebuild()
            loadedOnce = true
            updateBanner()

            if (autoTest)
                startDelayTest()
        }
    }

    private suspend fun loadData() {
        val extra = withClash {
            queryOverride(Clash.OverrideSlot.Persist).app.extraNodes
        }
        sources = extra?.let { ExtraNodesStore.sources(it) }
            ?: listOf(
                ExtraNodesStore.Source(null, "本地节点", null, emptyList())
            )

        val existingKeys = sources.flatMap { source ->
            source.nodes.map {
                source.keyOf(ExtraNodesStore.nodeName(it))
            }
        }.toSet()
        checkedKeys.clear()
        checkedKeys.addAll(
            extra?.include?.get(profileUuid).orEmpty()
                .filter { it in existingKeys }
        )
        position = extra?.position?.get(profileUuid) ?: "last"

        val active = try {
            withProfile { queryActive() }
        } catch (e: Exception) {
            null
        }
        isActiveProfile = active?.uuid?.toString() == profileUuid
        activeProfileName = active?.name

        delayCache = uiStore.proxyDelayCacheFor(profileUuid)

        // Current config groups (for the position choices and to
        // find the injected extra group). When this profile is
        // not active these are the active profile's groups.
        groupNames = try {
            withClash { queryProxyGroupNames(false) }
        } catch (e: Exception) {
            emptyList()
        }

        refreshKernelDelays()
    }

    // Finds the injected extra group in the running config and
    // reads its members' delays. Only meaningful when this
    // profile is active and at least one node is ticked.
    private suspend fun refreshKernelDelays() {
        extraGroupName = null
        kernelDelays = emptyMap()

        if (!isActiveProfile || checkedKeys.isEmpty())
            return

        val candidates = groupNames.filter {
            ExtraNodesLogic.isExtraGroupName(it)
        }
        if (candidates.isEmpty())
            return

        val tickedNames = tickedNodeNames()
        var bestGroup: String? = null
        var bestMembers: List<Proxy> = emptyList()
        var bestOverlap = -1

        for (candidate in candidates) {
            val members = try {
                withClash {
                    queryProxyGroup(candidate, ProxySort.Default).proxies
                }
            } catch (e: Exception) {
                continue
            }
            val overlap = members.count {
                ExtraNodesLogic.baseNodeName(it.name) in tickedNames
            }
            if (overlap > bestOverlap) {
                bestOverlap = overlap
                bestGroup = candidate
                bestMembers = members
            }
        }

        if (bestGroup == null || bestOverlap <= 0)
            return

        extraGroupName = bestGroup
        kernelDelays = bestMembers.associateBy {
            ExtraNodesLogic.baseNodeName(it.name)
        }
        writeBackDelayCache(bestMembers)
    }

    private fun tickedNodeNames(): Set<String> =
        sources.flatMap { source ->
            source.nodes.mapNotNull { node ->
                val name = ExtraNodesStore.nodeName(node)
                if (source.keyOf(name) in checkedKeys) name else null
            }
        }.toSet()

    private fun writeBackDelayCache(members: List<Proxy>) {
        val updates = mutableMapOf<
            String,
            com.github.kr328.clash.design.store.UiStore.DelayCacheEntry,
            >()
        for (member in members) {
            if (member.tested && member.lastTestAt > 0) {
                val entry =
                    com.github.kr328.clash.design.store.UiStore
                        .DelayCacheEntry(member.delay, member.lastTestAt)
                updates[member.name] = entry
                updates[ExtraNodesLogic.baseNodeName(member.name)] = entry
            }
        }
        if (updates.isNotEmpty())
            uiStore.updateProxyDelayCache(profileUuid, updates)
    }

    private fun updateBanner() {
        val total = sources.sumOf { it.nodes.size }
        page.setStatus(
            when {
                total == 0 ->
                    "还没有额外节点。先去「添加节点/订阅」添加，再回来勾选。"
                testing ->
                    "正在测已勾选节点的延迟…"
                !isActiveProfile ->
                    "这不是当前使用的订阅（当前是「${activeProfileName ?: "无"}」），" +
                        "只能显示上次测的延迟（缓存）。切到这个订阅后再打开，" +
                        "会自动测已勾选的节点。未勾选的节点不会测速。"
                checkedKeys.isEmpty() ->
                    "还没勾选节点。勾上后节点会加入这个订阅；" +
                        "未勾选的节点不会测速，只显示缓存延迟。"
                extraGroupName == null ->
                    "当前配置里还没找到额外节点组（可能 Clash 没运行，" +
                        "或刚改完勾选还没重载完），先显示缓存延迟。"
                else ->
                    "已勾选 ${checkedKeys.size} 个节点，延迟为当前配置实测/缓存。"
            }
        )
        testButton.isEnabled = !testing && canTest()
    }

    private fun canTest(): Boolean =
        isActiveProfile && checkedKeys.isNotEmpty() &&
            extraGroupName != null

    // ---- delay test ----

    private fun startDelayTest() {
        if (testing)
            return

        if (!canTest()) {
            updateBanner()
            return
        }

        testing = true
        updateBanner()

        launch {
            // Poll the group while the health check runs so
            // finished nodes show their delay immediately.
            val polling = launch {
                while (isActive) {
                    delay(500)
                    try {
                        refreshKernelDelays()
                        updateDelayLabels()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Keep polling; the final refresh reports.
                    }
                }
            }

            try {
                // Flush any pending tick first so the group being
                // tested is the group the user sees ticked, then
                // give the config reload a moment to land.
                if (savePending) {
                    saveJob?.cancel()
                    saveIncludeSuspend()
                    delay(800)
                    groupNames = try {
                        withClash { queryProxyGroupNames(false) }
                    } catch (e: Exception) {
                        groupNames
                    }
                    refreshKernelDelays()
                }

                val group = extraGroupName
                if (group != null) {
                    withClash {
                        healthCheck(
                            group,
                            uiStore.proxyTestUrl,
                            uiStore.proxyTestTimeoutSec * 1000,
                        )
                    }
                }
            } catch (e: CancellationException) {
                polling.cancel()
                testing = false
                throw e
            } catch (e: Throwable) {
                page.setStatus(
                    "测延迟失败：${e.message ?: e.javaClass.simpleName}"
                )
            } finally {
                polling.cancel()
            }

            testing = false
            try {
                refreshKernelDelays()
                delayCache = uiStore.proxyDelayCacheFor(profileUuid)
                updateDelayLabels()
            } catch (e: Exception) {
                // Banner below still reflects the state.
            }
            updateBanner()
        }
    }

    private fun delayLabelFor(source: ExtraNodesStore.Source, nodeName: String): String {
        // Kernel delay only for ticked nodes (they are the ones
        // injected); everything else is cache only.
        if (source.keyOf(nodeName) in checkedKeys) {
            kernelDelays[nodeName]?.let { proxy ->
                if (proxy.tested)
                    return ExtraNodesLogic.delayText(true, proxy.delay)
            }
        }

        val entry = delayCache[nodeName]
            ?: delayCache["$nodeName（额外）"]
            ?: return ExtraNodesLogic.delayText(false, 0)

        return ExtraNodesLogic.delayText(true, entry.delay)
    }

    private fun updateDelayLabels() {
        for (source in sources) {
            for (node in source.nodes) {
                val name = ExtraNodesStore.nodeName(node)
                delayLabels[source.keyOf(name)]?.text =
                    "${ExtraNodesStore.nodeType(node)} · " +
                    delayLabelFor(source, name)
            }
        }
    }

    // ---- position ----

    private fun setupPositionSpinner() {
        val options = mutableListOf<Pair<String, String>>()
        options.add("last" to "放在最后（默认）")
        options.add("first" to "放在最前")

        val anchors = groupNames.filter {
            !ExtraNodesLogic.isExtraGroupName(it)
        }
        for (group in anchors) {
            options.add(
                ExtraNodesLogic.positionAfter(group) to
                    "放在「$group」后面"
            )
        }

        // Keep a stored anchor that is not in the current config
        // (e.g. chosen while another profile was active) so it
        // is not silently lost.
        val storedAnchor = ExtraNodesLogic.afterGroup(position)
        if (storedAnchor != null && storedAnchor !in anchors) {
            options.add(position to "放在「$storedAnchor」后面")
        }

        positionOptions = options
        positionSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            options.map { it.second },
        ).apply {
            setDropDownViewResource(
                android.R.layout.simple_spinner_dropdown_item
            )
        }
        val selected = options.indexOfFirst { it.first == position }
            .takeIf { it >= 0 } ?: 0
        positionSpinner.setSelection(selected)
        positionSpinner.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    index: Int,
                    id: Long,
                ) {
                    // The initial selection callback reports the
                    // stored position and is ignored by the
                    // equality check below.
                    val chosen = positionOptions.getOrNull(index)?.first
                        ?: return
                    if (chosen == position)
                        return
                    position = chosen
                    savePosition()
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
    }

    private fun savePosition() {
        launchSafe {
            withClash {
                val override = queryOverride(Clash.OverrideSlot.Persist)
                val extra = override.app.extraNodes
                    ?: ConfigurationOverride.ExtraNodes().also {
                        override.app.extraNodes = it
                    }
                ExtraNodesStore.setPosition(extra, profileUuid, position)
                patchOverride(Clash.OverrideSlot.Persist, override)
            }
            page.setStatus("额外节点组位置已保存，配置已重载。")
        }
    }

    // ---- include saving ----

    // Ordered include keys: source order, then node order.
    private fun orderedCheckedKeys(): List<String> =
        sources.flatMap { source ->
            source.nodes.mapNotNull { node ->
                val key = source.keyOf(ExtraNodesStore.nodeName(node))
                if (key in checkedKeys) key else null
            }
        }

    private fun scheduleSaveInclude() {
        savePending = true
        saveJob?.cancel()
        saveJob = launch {
            delay(400)
            try {
                saveIncludeSuspend()

                // The patch reloads the config; give it a moment,
                // then pick up the (possibly newly created) extra
                // group so the test button and delays are current.
                if (isActiveProfile && !testing) {
                    delay(900)
                    groupNames = try {
                        withClash { queryProxyGroupNames(false) }
                    } catch (e: Exception) {
                        groupNames
                    }
                    refreshKernelDelays()
                    updateDelayLabels()
                    updateBanner()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                page.setStatus(
                    "保存勾选失败：${e.message ?: e.javaClass.simpleName}"
                )
            }
        }
    }

    private fun saveIncludeNow() {
        // Detached scope: leaving the page destroys the activity
        // scope, and a tick made just before leaving must not be
        // lost to that cancellation.
        CoroutineScope(Dispatchers.Main).launch {
            try {
                saveIncludeSuspend()
            } catch (e: Exception) {
                // Page is going away; nothing to report to.
            }
        }
    }

    private suspend fun saveIncludeSuspend() {
        val keys = orderedCheckedKeys()
        withClash {
            val override = queryOverride(Clash.OverrideSlot.Persist)
            val extra = override.app.extraNodes
                ?: ConfigurationOverride.ExtraNodes().also {
                    override.app.extraNodes = it
                }
            ExtraNodesStore.setInclude(extra, profileUuid, keys)
            patchOverride(Clash.OverrideSlot.Persist, override)
        }
        savePending = false
    }

    // ---- list rendering ----

    private fun sourceKey(source: ExtraNodesStore.Source): String =
        source.id ?: LOCAL_SOURCE_KEY

    private fun filteredNodes(
        source: ExtraNodesStore.Source,
    ): List<JSONObject> {
        if (searchQuery.isEmpty())
            return source.nodes

        return source.nodes.filter { node ->
            ExtraNodesStore.nodeName(node)
                .contains(searchQuery, ignoreCase = true) ||
                ExtraNodesStore.nodeType(node)
                    .contains(searchQuery, ignoreCase = true)
        }
    }

    private fun checkedCount(source: ExtraNodesStore.Source): Int =
        source.nodes.count {
            source.keyOf(ExtraNodesStore.nodeName(it)) in checkedKeys
        }

    // While searching, sources are always expanded so matches
    // are visible; the stored collapse state applies again when
    // the search is cleared.
    private fun effectiveCollapsed(source: ExtraNodesStore.Source): Boolean =
        searchQuery.isEmpty() && collapsed[sourceKey(source)] == true

    private fun headerText(source: ExtraNodesStore.Source): String {
        val arrow = if (effectiveCollapsed(source)) "▶" else "▼"
        return "$arrow ${source.title}（已勾 ${checkedCount(source)}/" +
            "${source.nodes.size}）"
    }

    private fun rebuild() {
        if (!::page.isInitialized)
            return

        page.content.removeAllViews()
        sourceBodies.clear()
        sourceTitles.clear()
        delayLabels.clear()
        nodeCheckBoxes.clear()

        val total = sources.sumOf { it.nodes.size }
        if (total == 0) {
            page.content.addView(ui.spacer(12))
            page.content.addView(
                ui.button("去添加节点/订阅") {
                    startActivity(LocalNodesActivity::class.intent)
                }
            )
            return
        }

        for (source in sources)
            page.content.addView(buildSource(source))
    }

    private fun buildSource(source: ExtraNodesStore.Source): View {
        val key = sourceKey(source)
        val filtered = filteredNodes(source)
        val isCollapsed = collapsed.getOrPut(key) {
            ExtraNodesLogic.defaultCollapsed(sources.size, source.nodes.size)
        } && searchQuery.isEmpty()

        val column = ui.column()
        column.addView(ui.spacer(14))

        val header = ui.row()
        val title = ui.label(headerText(source), 16f, bold = true)
        title.setPadding(0, ui.dp(6), 0, ui.dp(6))
        title.setOnClickListener { toggleCollapsed(source) }
        sourceTitles[key] = title
        header.addView(title, ui.weighted())
        column.addView(header)

        // Select-all / select-none act on the nodes currently
        // shown, so during a search they only touch matches.
        val actions = ui.row()
        actions.addView(
            ui.button("全选") { setCheckedForFiltered(source, true) }
                .apply { isEnabled = filtered.isNotEmpty() }
        )
        actions.addView(
            ui.button("全不选") { setCheckedForFiltered(source, false) }
                .apply { isEnabled = filtered.isNotEmpty() }
        )
        column.addView(actions)

        val body = ui.column()
        body.visibility = if (isCollapsed) View.GONE else View.VISIBLE
        sourceBodies[key] = body

        if (filtered.isEmpty()) {
            body.addView(
                ui.label(
                    if (searchQuery.isEmpty()) "（没有节点）"
                    else "（没有搜到的节点）",
                    13f,
                ).apply { setPadding(ui.dp(8), ui.dp(6), 0, ui.dp(6)) }
            )
        }

        for (node in filtered)
            body.addView(buildNodeRow(source, node))

        column.addView(body)
        return column
    }

    private fun buildNodeRow(
        source: ExtraNodesStore.Source,
        node: JSONObject,
    ): View {
        val name = ExtraNodesStore.nodeName(node)
        val key = source.keyOf(name)

        val row = ui.row()
        val checkBox = CheckBox(this).apply {
            text = name
            textSize = 15f
            isChecked = key in checkedKeys
            setOnCheckedChangeListener { _, checked ->
                if (checked) checkedKeys.add(key)
                else checkedKeys.remove(key)
                sourceTitles[sourceKey(source)]?.text = headerText(source)
                // Delay source changes with the tick (kernel vs
                // cache), refresh this row's label.
                delayLabels[key]?.text =
                    "${ExtraNodesStore.nodeType(node)} · " +
                    delayLabelFor(source, name)
                updateBanner()
                scheduleSaveInclude()
            }
        }
        nodeCheckBoxes[key] = checkBox
        row.addView(checkBox, ui.weighted())

        val delayLabel = ui.label(
            "${ExtraNodesStore.nodeType(node)} · " +
                delayLabelFor(source, name),
            13f,
        )
        delayLabels[key] = delayLabel
        row.addView(delayLabel)

        return row
    }

    private fun toggleCollapsed(source: ExtraNodesStore.Source) {
        if (searchQuery.isNotEmpty())
            return

        val key = sourceKey(source)
        val nowCollapsed = collapsed[key] != true
        collapsed[key] = nowCollapsed
        sourceBodies[key]?.visibility =
            if (nowCollapsed) View.GONE else View.VISIBLE
        sourceTitles[key]?.text = headerText(source)
    }

    private fun setCheckedForFiltered(
        source: ExtraNodesStore.Source,
        checked: Boolean,
    ) {
        for (node in filteredNodes(source)) {
            val key = source.keyOf(ExtraNodesStore.nodeName(node))
            if (checked) checkedKeys.add(key)
            else checkedKeys.remove(key)
            // Setting isChecked fires the row listener, which
            // updates the header and schedules the save.
            nodeCheckBoxes[key]?.isChecked = checked
        }
        sourceTitles[sourceKey(source)]?.text = headerText(source)
        scheduleSaveInclude()
    }

    companion object {
        private const val LOCAL_SOURCE_KEY = "\u0000local"
    }
}
