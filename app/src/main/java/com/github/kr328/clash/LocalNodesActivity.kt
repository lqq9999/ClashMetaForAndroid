package com.github.kr328.clash

import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.ConfigurationOverride
import com.github.kr328.clash.util.ClipboardPaste
import com.github.kr328.clash.util.ExtraNodesLogic
import com.github.kr328.clash.util.ExtraNodesStore
import com.github.kr328.clash.util.ShareLinkParser
import com.github.kr328.clash.util.SimplePageDesign
import com.github.kr328.clash.util.UiBuilder
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import org.json.JSONObject

// Local extra nodes page: nodes added by share link plus
// pure-node subscriptions, stored in the persist override
// (clash-for-android.extra-nodes). Every change patches the
// override, which reloads the config so injected nodes update
// at once. These nodes are not profiles and can never be
// selected as the current configuration; they only join a
// profile when ticked on the include page.
class LocalNodesActivity : BaseActivity<SimplePageDesign>() {
    private lateinit var ui: UiBuilder
    private lateinit var page: SimplePageDesign
    private lateinit var addNodesButton: Button
    private lateinit var addSubscriptionButton: Button

    private var sources: List<ExtraNodesStore.Source> = emptyList()
    private var delayCache: Map<String, com.github.kr328.clash.design.store.UiStore.DelayCacheEntry> =
        emptyMap()
    private var searchQuery: String = ""
    private var busy: Boolean = false
    private var loadedOnce: Boolean = false
    private var seenFirstStart: Boolean = false

    private val expanded = mutableMapOf<String, Boolean>()
    private val selectedBySource = mutableMapOf<String, MutableSet<String>>()
    private val sourceBodies = mutableMapOf<String, LinearLayout>()
    private val sourceTitles = mutableMapOf<String, TextView>()
    private val deleteButtons = mutableMapOf<String, Button>()
    private val nodeCheckBoxes = mutableMapOf<String, CheckBox>()

    private var lastSubscriptionName: String = ""
    private var lastSubscriptionUrl: String = ""

    override suspend fun main() {
        ui = UiBuilder(this)
        page = SimplePageDesign(
            this,
            title = "添加节点/订阅",
            subtitle = "这里添加的节点可以勾选加入任意订阅（在订阅卡片菜单里点「包含额外节点」）。" +
                "节点订阅只提取里面的节点，不会当普通订阅导入。",
        )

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

        val actions = ui.row()
        addNodesButton = ui.button("添加节点") { showAddNodesDialog() }
        addSubscriptionButton =
            ui.button("添加节点订阅") { showAddSubscriptionDialog() }
        actions.addView(addNodesButton, ui.weighted())
        actions.addView(addSubscriptionButton, ui.weighted())
        page.controls.addView(actions)

        setContentDesign(page)
        page.setStatus("正在读取…")
        reload()

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    // Returning to the page: delays may have been
                    // tested elsewhere meanwhile. The first start
                    // is the initial load above.
                    if (it == Event.ActivityStart) {
                        if (!seenFirstStart) {
                            seenFirstStart = true
                        } else if (loadedOnce && !busy) {
                            reload()
                        }
                    }
                }
            }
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

    private fun reload(status: String? = null) {
        launchSafe {
            loadData()
            rebuild()
            loadedOnce = true
            if (status != null)
                page.setStatus(status)
            else if (page.statusView.text.toString() == "正在读取…")
                page.setStatus(summaryText())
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

        val activeUuid = try {
            withProfile { queryActive() }?.uuid?.toString()
        } catch (e: Exception) {
            null
        }
        delayCache = uiStore.proxyDelayCacheFor(activeUuid)
    }

    private fun summaryText(): String {
        val total = sources.sumOf { it.nodes.size }
        return if (total == 0) {
            "还没有节点。点「添加节点」粘贴分享链接，或点「添加节点订阅」填纯节点订阅链接。"
        } else {
            "共 $total 个节点。勾选后可批量删除；点节点右侧「编辑」改常用字段。"
        }
    }

    // Applies a change to a fresh copy of the override and
    // patches it back, which broadcasts override-changed and
    // reloads the config. Returns the status message to show.
    private fun mutate(
        block: (ConfigurationOverride.ExtraNodes) -> String,
    ) {
        launchSafe {
            val (message, updated) = withClash {
                val override = queryOverride(Clash.OverrideSlot.Persist)
                val extra = override.app.extraNodes
                    ?: ConfigurationOverride.ExtraNodes().also {
                        override.app.extraNodes = it
                    }
                val message = block(extra)
                patchOverride(Clash.OverrideSlot.Persist, override)
                message to ExtraNodesStore.sources(extra)
            }

            sources = updated
            rebuild()
            page.setStatus(message)
        }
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

    private fun delayLabel(nodeName: String): String {
        val entry = delayCache[nodeName]
            ?: delayCache["$nodeName（额外）"]
            ?: return ExtraNodesLogic.delayText(false, 0)

        return ExtraNodesLogic.delayText(true, entry.delay)
    }

    private fun rebuild() {
        if (!::page.isInitialized)
            return

        addNodesButton.isEnabled = !busy
        addSubscriptionButton.isEnabled = !busy

        page.content.removeAllViews()
        sourceBodies.clear()
        sourceTitles.clear()
        deleteButtons.clear()
        nodeCheckBoxes.clear()

        for (source in sources)
            page.content.addView(buildSource(source))
    }

    // While searching, sources are always expanded so matches
    // are visible; the stored expand state applies again when
    // the search is cleared.
    private fun effectiveExpanded(source: ExtraNodesStore.Source): Boolean =
        searchQuery.isNotEmpty() || expanded[sourceKey(source)] == true

    private fun headerText(
        source: ExtraNodesStore.Source,
        filteredCount: Int,
    ): String {
        val arrow = if (effectiveExpanded(source)) "▼" else "▶"
        val count = if (searchQuery.isEmpty()) {
            "${source.nodes.size} 个节点"
        } else {
            "搜到 $filteredCount / ${source.nodes.size} 个节点"
        }
        return "$arrow ${source.title}（$count）"
    }

    private fun buildSource(source: ExtraNodesStore.Source): View {
        val key = sourceKey(source)
        val filtered = filteredNodes(source)
        val isExpanded = expanded.getOrPut(key) {
            source.nodes.size <= 30
        } || searchQuery.isNotEmpty()

        val column = ui.column()
        column.addView(ui.spacer(14))

        val header = ui.row()
        val title = ui.label(headerText(source, filtered.size), 16f, bold = true)
        title.setPadding(0, ui.dp(6), 0, ui.dp(6))
        title.setOnClickListener { toggleExpanded(source) }
        sourceTitles[key] = title
        header.addView(title, ui.weighted())

        val deleteSourceButton = ui.button("删除来源") {
            confirmDeleteSource(source)
        }.apply { isEnabled = !busy && source.nodes.isNotEmpty() }
        header.addView(deleteSourceButton)
        column.addView(header)

        if (source.url != null) {
            column.addView(
                ui.label(
                    "节点订阅 · ${ExtraNodesStore.deriveSubscriptionName(source.url)}" +
                        "（只提取节点，刷新会替换全部节点）",
                    12f,
                )
            )
        }

        val actions = ui.row()
        val selectAllButton = ui.button("全选") { toggleSelectAll(source) }
            .apply { isEnabled = !busy && filtered.isNotEmpty() }
        actions.addView(selectAllButton)

        val deleteSelectedButton = ui.button("") {
            confirmDeleteSelected(source)
        }
        deleteButtons[key] = deleteSelectedButton
        actions.addView(deleteSelectedButton)

        if (source.url != null) {
            val refreshButton = ui.button("刷新订阅") {
                fetchSubscription(null, source.url)
            }.apply { isEnabled = !busy }
            actions.addView(refreshButton)
        }
        column.addView(actions)
        updateDeleteButton(source)

        val body = ui.column()
        body.visibility = if (isExpanded) View.VISIBLE else View.GONE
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
        val key = sourceKey(source)
        val name = ExtraNodesStore.nodeName(node)
        val type = ExtraNodesStore.nodeType(node)

        val row = ui.row()
        val checkBox = CheckBox(this).apply {
            text = name
            textSize = 15f
            isChecked = selectedBySource[key]?.contains(name) == true
            setOnCheckedChangeListener { _, checked ->
                val selected = selectedBySource.getOrPut(key) { mutableSetOf() }
                if (checked) selected.add(name) else selected.remove(name)
                updateDeleteButton(source)
            }
        }
        nodeCheckBoxes["$key\n$name"] = checkBox
        row.addView(checkBox, ui.weighted())

        row.addView(
            ui.label("$type · ${delayLabel(name)}", 13f).apply {
                setPadding(ui.dp(6), 0, ui.dp(2), 0)
            }
        )

        row.addView(
            ui.button("编辑") { showEditNodeDialog(source, node) }
                .apply { isEnabled = !busy }
        )

        return row
    }

    private fun updateDeleteButton(source: ExtraNodesStore.Source) {
        val key = sourceKey(source)
        val count = selectedBySource[key]?.size ?: 0
        deleteButtons[key]?.apply {
            text = "删除选中（$count）"
            isEnabled = !busy && count > 0
        }
    }

    private fun toggleExpanded(source: ExtraNodesStore.Source) {
        if (searchQuery.isNotEmpty())
            return

        val key = sourceKey(source)
        val nowExpanded = expanded[key] != true
        expanded[key] = nowExpanded
        sourceBodies[key]?.visibility =
            if (nowExpanded) View.VISIBLE else View.GONE
        sourceTitles[key]?.text =
            headerText(source, filteredNodes(source).size)
    }

    // Select-all acts on the nodes currently shown (the search
    // result when searching); tapping again deselects them.
    private fun toggleSelectAll(source: ExtraNodesStore.Source) {
        val key = sourceKey(source)
        val filtered = filteredNodes(source)
        val selected = selectedBySource.getOrPut(key) { mutableSetOf() }
        val names = filtered.map { ExtraNodesStore.nodeName(it) }
        val select = !names.all { it in selected }

        for (name in names) {
            if (select) selected.add(name) else selected.remove(name)
            nodeCheckBoxes["$key\n$name"]?.isChecked = select
        }
        updateDeleteButton(source)
    }

    // ---- add nodes ----

    private fun dialogColumn(): LinearLayout = ui.column().apply {
        setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0)
    }

    private fun showAddNodesDialog() {
        val column = dialogColumn()
        column.addView(
            ui.label(
                "一行一个分享链接（ss / vmess / vless / trojan / hy2 / " +
                    "tuic / anytls / socks5 / http / wireguard）。也可以粘贴 base64 " +
                    "订阅或 Clash 配置，会自动提取节点。重名会自动加后缀，" +
                    "已有的本地节点不会被覆盖。",
                13f,
            )
        )
        val input = EditText(this).apply {
            hint = "粘贴分享链接，一行一个"
            minLines = 6
            gravity = android.view.Gravity.TOP
        }
        column.addView(input)
        val dialogStatus = ui.label("", 13f)
        column.addView(dialogStatus)

        val dialog = AlertDialog.Builder(this)
            .setTitle("添加节点")
            .setView(ScrollView(this).apply { addView(column) })
            .setPositiveButton("添加", null)
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener {
                    val text = input.text.toString()
                    val lines = text.lines()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                    var nodes = ShareLinkParser.parseLinks(text)
                    var bad = lines.size - nodes.size
                    var error: String? = null

                    if (nodes.isEmpty()) {
                        val extracted = ShareLinkParser.extractNodes(text)
                        nodes = extracted.nodes
                        error = extracted.error
                        bad = 0
                    }

                    if (nodes.isEmpty()) {
                        dialogStatus.text =
                            error ?: "没有识别到节点，请检查粘贴的内容"
                        return@setOnClickListener
                    }

                    dialog.dismiss()
                    mutate { extra ->
                        val result = ExtraNodesStore.addLocal(extra, nodes)
                        buildString {
                            append("已添加 ${result.added} 个本地节点")
                            if (result.renamed > 0)
                                append("，其中 ${result.renamed} 个重名已自动加后缀")
                            if (bad > 0)
                                append("，$bad 行没识别到链接已跳过")
                            append("。去订阅卡片菜单「包含额外节点」里勾选加入订阅。")
                        }
                    }
                }
        }
        dialog.show()
    }

    // ---- add / refresh subscription ----

    private fun showAddSubscriptionDialog() {
        val column = dialogColumn()
        column.addView(
            ui.label(
                "填纯节点订阅链接，只提取里面的节点，不会当普通订阅导入。" +
                    "重复填同一个链接等于刷新已有订阅，节点会被新拉到的替换。",
                13f,
            )
        )
        val nameInput = EditText(this).apply {
            hint = "订阅名（可空，自动用域名）"
            setSingleLine(true)
            setText(lastSubscriptionName)
        }
        val urlInput = EditText(this).apply {
            hint = "节点订阅链接（https://…）"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_URI
            setText(lastSubscriptionUrl)
        }
        column.addView(nameInput)
        column.addView(urlInput)
        val dialogStatus = ui.label("", 13f)
        column.addView(dialogStatus)

        val dialog = AlertDialog.Builder(this)
            .setTitle("添加节点订阅")
            .setView(ScrollView(this).apply { addView(column) })
            .setPositiveButton("拉取并添加", null)
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            if (urlInput.text.isNullOrBlank()) {
                launch {
                    try {
                        ClipboardPaste.maybeFill(
                            this@LocalNodesActivity, uiStore,
                        ) { url ->
                            if (dialog.isShowing &&
                                urlInput.text.isNullOrBlank()
                            ) {
                                urlInput.setText(url)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // Clipboard is a convenience only.
                    }
                }
            }

            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener {
                    val url = urlInput.text.toString().trim()
                    if (!url.startsWith("http://", true) &&
                        !url.startsWith("https://", true)
                    ) {
                        dialogStatus.text = "链接要以 http:// 或 https:// 开头"
                        return@setOnClickListener
                    }

                    lastSubscriptionName = nameInput.text.toString().trim()
                    lastSubscriptionUrl = url
                    dialog.dismiss()
                    fetchSubscription(lastSubscriptionName, url)
                }
        }
        dialog.show()
    }

    private fun fetchSubscription(name: String?, url: String) {
        if (busy)
            return

        busy = true
        rebuild()
        page.setStatus("正在拉取节点订阅…")

        launch {
            try {
                val nodes = withContext(Dispatchers.IO) {
                    ExtraNodesStore.fetchSubscriptionNodes(url)
                }

                val (result, updated) = withClash {
                    val override = queryOverride(Clash.OverrideSlot.Persist)
                    val extra = override.app.extraNodes
                        ?: ConfigurationOverride.ExtraNodes().also {
                            override.app.extraNodes = it
                        }
                    val result = ExtraNodesStore.upsertSubscription(
                        extra, name, url, nodes,
                    )
                    patchOverride(Clash.OverrideSlot.Persist, override)
                    result to ExtraNodesStore.sources(extra)
                }

                sources = updated
                busy = false
                rebuild()
                page.setStatus(
                    buildString {
                        if (result.refreshed) {
                            append("已刷新节点订阅「${result.name}」：")
                        } else {
                            append("已添加节点订阅「${result.name}」：")
                        }
                        append("${result.count} 个节点")
                        if (result.renamed > 0)
                            append("（${result.renamed} 个重名已自动加后缀）")
                        if (result.refreshed)
                            append("，消失节点的包含勾选已清理")
                        append("。")
                    }
                )
            } catch (e: CancellationException) {
                busy = false
                throw e
            } catch (e: Throwable) {
                busy = false
                rebuild()
                page.setStatus(
                    "拉取失败：${e.message ?: e.javaClass.simpleName}。" +
                        "旧节点保留不变。"
                )
            }
        }
    }

    // ---- delete ----

    private fun confirmDialog(
        title: String,
        message: String,
        confirmText: String,
        onConfirm: () -> Unit,
    ) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(confirmText) { _, _ -> onConfirm() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDeleteSelected(source: ExtraNodesStore.Source) {
        val key = sourceKey(source)
        val names = selectedBySource[key]?.toSet().orEmpty()
        if (names.isEmpty())
            return

        confirmDialog(
            title = "删除节点",
            message = "确定删除「${source.title}」里选中的 ${names.size} 个节点吗？\n" +
                "各订阅里对这些节点的包含勾选会一起清理。",
            confirmText = "删除",
        ) {
            selectedBySource[key]?.clear()
            mutate { extra ->
                val removed =
                    ExtraNodesStore.deleteNodes(extra, source.id, names)
                "已删除 $removed 个节点，包含勾选已同步清理。"
            }
        }
    }

    private fun confirmDeleteSource(source: ExtraNodesStore.Source) {
        val message = if (source.id == null) {
            "确定删除全部本地节点（${source.nodes.size} 个）吗？\n" +
                "各订阅里对这些节点的包含勾选会一起清理。"
        } else {
            "确定删除节点订阅「${source.title}」（${source.nodes.size} 个节点）吗？\n" +
                "各订阅里对这些节点的包含勾选会一起清理。"
        }

        confirmDialog(
            title = "删除来源",
            message = message,
            confirmText = "删除",
        ) {
            selectedBySource.remove(sourceKey(source))
            expanded.remove(sourceKey(source))
            mutate { extra ->
                val removed =
                    ExtraNodesStore.deleteSource(extra, source.id)
                "已删除「${source.title}」的 $removed 个节点，包含勾选已同步清理。"
            }
        }
    }

    // ---- edit node ----

    private enum class FieldKind { TEXT, PASSWORD, INT, BOOL }

    private data class FieldSpec(
        val key: String,
        val label: String,
        val kind: FieldKind,
        val required: Boolean = false,
    )

    // Common fields per protocol. A field also shows when the
    // node already carries it, whatever the type. Everything not
    // shown here is preserved untouched on save.
    private fun fieldSpecs(node: JSONObject): List<FieldSpec> {
        val type = ExtraNodesStore.nodeType(node).lowercase()
        val specs = mutableListOf<FieldSpec>()

        fun add(
            key: String,
            label: String,
            kind: FieldKind,
            required: Boolean = false,
            types: Set<String> = emptySet(),
        ) {
            if (type in types || node.has(key))
                specs.add(FieldSpec(key, label, kind, required))
        }

        specs.add(FieldSpec("name", "节点名", FieldKind.TEXT, required = true))
        specs.add(FieldSpec("server", "服务器", FieldKind.TEXT, required = true))
        specs.add(FieldSpec("port", "端口", FieldKind.INT, required = true))

        add(
            "password", "密码", FieldKind.PASSWORD,
            required = type in setOf(
                "ss", "trojan", "hysteria2", "tuic", "snell", "anytls",
            ),
            types = setOf(
                "ss", "trojan", "hysteria2", "tuic", "snell", "anytls",
                "socks5", "http", "ssh",
            ),
        )
        add("username", "用户名", FieldKind.TEXT, types = setOf("socks5", "http", "ssh"))
        add(
            "uuid", "UUID", FieldKind.TEXT,
            required = type in setOf("vmess", "vless", "tuic"),
            types = setOf("vmess", "vless", "tuic"),
        )
        add("cipher", "加密方式", FieldKind.TEXT, types = setOf("ss", "vmess"))
        add("alterId", "alterId", FieldKind.INT, types = setOf("vmess"))
        add("flow", "flow", FieldKind.TEXT, types = setOf("vless"))
        add(
            "network", "传输方式（network）", FieldKind.TEXT,
            types = setOf("vmess", "vless", "trojan"),
        )
        add(
            "sni", "SNI", FieldKind.TEXT,
            types = setOf("trojan", "hysteria2", "tuic", "socks5", "http"),
        )
        add("servername", "servername", FieldKind.TEXT, types = setOf("vmess", "vless"))
        add(
            "tls", "TLS", FieldKind.BOOL,
            types = setOf("vmess", "vless", "trojan", "http", "socks5"),
        )
        add(
            "skip-cert-verify", "跳过证书验证", FieldKind.BOOL,
            types = setOf(
                "vmess", "vless", "trojan", "hysteria2", "tuic",
                "http", "socks5",
            ),
        )
        add(
            "udp", "UDP", FieldKind.BOOL,
            types = setOf("ss", "vmess", "vless", "trojan", "socks5", "wireguard"),
        )
        add("obfs", "混淆（obfs）", FieldKind.TEXT, types = setOf("hysteria2"))
        add("obfs-password", "混淆密码", FieldKind.PASSWORD, types = setOf("hysteria2"))
        add(
            "congestion-controller", "拥塞控制", FieldKind.TEXT,
            types = setOf("tuic"),
        )
        add("plugin", "插件（plugin）", FieldKind.TEXT)
        add(
            "private-key", "私钥（private-key）", FieldKind.TEXT,
            required = type == "wireguard",
            types = setOf("wireguard"),
        )
        add(
            "public-key", "公钥（public-key）", FieldKind.TEXT,
            required = type == "wireguard",
            types = setOf("wireguard"),
        )
        add("pre-shared-key", "预共享密钥", FieldKind.TEXT, types = setOf("wireguard"))
        add("ip", "本地 IPv4（ip）", FieldKind.TEXT, types = setOf("wireguard"))
        add("ipv6", "本地 IPv6（ipv6）", FieldKind.TEXT, types = setOf("wireguard"))
        add("mtu", "MTU", FieldKind.INT, types = setOf("wireguard"))
        add("ports", "端口跳跃（ports）", FieldKind.TEXT)
        add("fingerprint", "证书指纹", FieldKind.TEXT)
        add("client-fingerprint", "客户端指纹", FieldKind.TEXT)

        return specs
    }

    private fun showEditNodeDialog(
        source: ExtraNodesStore.Source,
        node: JSONObject,
    ) {
        val oldName = ExtraNodesStore.nodeName(node)
        val type = ExtraNodesStore.nodeType(node)
        val specs = fieldSpecs(node)

        val column = dialogColumn()
        column.addView(
            ui.label(
                "类型：$type（不能改）。这里只编辑常用字段；" +
                    "没显示的冷门字段会原样保留，不会丢。",
                13f,
            )
        )
        if (source.id != null) {
            column.addView(
                ui.label(
                    "注意：这是节点订阅里的节点，刷新订阅后这里的修改会被覆盖。",
                    13f,
                )
            )
        }

        val inputs = mutableMapOf<String, EditText>()
        val switches = mutableMapOf<String, Switch>()

        for (spec in specs) {
            if (spec.kind == FieldKind.BOOL) {
                val switch = Switch(this).apply {
                    text = spec.label
                    textSize = 15f
                    isChecked = node.optBoolean(spec.key, false)
                    setPadding(0, ui.dp(8), 0, ui.dp(8))
                }
                switches[spec.key] = switch
                column.addView(switch)
            } else {
                column.addView(
                    ui.label(spec.label, 13f).apply {
                        setPadding(0, ui.dp(10), 0, 0)
                    }
                )
                val input = EditText(this).apply {
                    setSingleLine(true)
                    setText(
                        if (node.has(spec.key)) node.opt(spec.key).toString()
                        else ""
                    )
                    inputType = when (spec.kind) {
                        FieldKind.PASSWORD ->
                            InputType.TYPE_CLASS_TEXT or
                                InputType.TYPE_TEXT_VARIATION_PASSWORD
                        FieldKind.INT -> InputType.TYPE_CLASS_NUMBER
                        else -> InputType.TYPE_CLASS_TEXT
                    }
                }
                inputs[spec.key] = input
                column.addView(input)
            }
        }

        val dialogStatus = ui.label("", 13f)
        column.addView(dialogStatus)

        val dialog = AlertDialog.Builder(this)
            .setTitle("编辑节点")
            .setView(ScrollView(this).apply { addView(column) })
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener {
                    val edited = JSONObject(node.toString())

                    for (spec in specs) {
                        when (spec.kind) {
                            FieldKind.BOOL ->
                                edited.put(spec.key, switches[spec.key]?.isChecked == true)
                            FieldKind.INT -> {
                                val text = inputs[spec.key]?.text
                                    ?.toString()?.trim().orEmpty()
                                if (text.isEmpty()) {
                                    if (spec.required) {
                                        dialogStatus.text = "${spec.label}不能为空"
                                        return@setOnClickListener
                                    }
                                    edited.remove(spec.key)
                                } else {
                                    val value = text.toIntOrNull()
                                    if (value == null ||
                                        (spec.key == "port" && value !in 1..65535)
                                    ) {
                                        dialogStatus.text =
                                            if (spec.key == "port") {
                                                "端口要是 1-65535 的数字"
                                            } else {
                                                "${spec.label}要是数字"
                                            }
                                        return@setOnClickListener
                                    }
                                    edited.put(spec.key, value)
                                }
                            }
                            FieldKind.TEXT, FieldKind.PASSWORD -> {
                                val raw = inputs[spec.key]?.text?.toString().orEmpty()
                                // Passwords keep their exact value;
                                // everything else is trimmed.
                                val text = if (spec.kind == FieldKind.PASSWORD) {
                                    raw
                                } else {
                                    raw.trim()
                                }
                                if (text.isEmpty()) {
                                    if (spec.required) {
                                        dialogStatus.text = "${spec.label}不能为空"
                                        return@setOnClickListener
                                    }
                                    edited.remove(spec.key)
                                } else {
                                    edited.put(spec.key, text)
                                }
                            }
                        }
                    }

                    val wantedName = ExtraNodesStore.nodeName(edited)
                    dialog.dismiss()
                    mutate { extra ->
                        val finalName = ExtraNodesStore.replaceNode(
                            extra, source.id, oldName, edited,
                        )
                        if (finalName != wantedName) {
                            "已保存。名字和已有节点重名，已自动改成「$finalName」，" +
                                "包含勾选已同步。"
                        } else {
                            "已保存节点「$finalName」，包含勾选已同步。"
                        }
                    }
                }
        }
        dialog.show()
    }

    companion object {
        private const val LOCAL_SOURCE_KEY = "\u0000local"
    }
}
