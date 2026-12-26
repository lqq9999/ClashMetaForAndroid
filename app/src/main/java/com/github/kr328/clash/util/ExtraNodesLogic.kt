package com.github.kr328.clash.util

// Pure helpers for the extra-nodes store (local nodes and
// pure-node subscriptions injected into profiles). No Android or
// JSON types here so the key/include bookkeeping can be unit
// tested on the JVM. Keys are "local|<node name>" and
// "sub|<subscription name>|<node name>", matching the Go config
// processor (selectExtraNodes in process.go).
object ExtraNodesLogic {
    fun localKey(nodeName: String): String = "local|$nodeName"

    fun subKey(subscriptionName: String, nodeName: String): String =
        "sub|$subscriptionName|$nodeName"

    // name unchanged when free, otherwise name（2）, name（3）, ...
    fun uniqueName(name: String, taken: Set<String>): String {
        if (name !in taken)
            return name

        var index = 2
        while ("$name（$index）" in taken)
            index++

        return "$name（$index）"
    }

    data class DedupeResult(
        val names: List<String>,
        val renamed: Int,
    )

    // Final names for incoming nodes given the names already in
    // the same source; duplicates inside the incoming batch are
    // suffixed too, so every node in a source keeps a unique key.
    fun dedupeNames(
        existing: Collection<String>,
        incoming: List<String>,
    ): DedupeResult {
        val taken = existing.toMutableSet()
        var renamed = 0
        val names = incoming.map { name ->
            val unique = uniqueName(name, taken)
            if (unique != name)
                renamed++
            taken.add(unique)
            unique
        }

        return DedupeResult(names, renamed)
    }

    // Moves every include reference from oldKey to newKey (node
    // renamed), preserving order and dropping duplicates that the
    // rename would create.
    fun renameInclude(
        include: Map<String, List<String>>,
        oldKey: String,
        newKey: String,
    ): Map<String, List<String>> {
        if (oldKey == newKey)
            return include

        return include.mapValues { (_, keys) ->
            keys.map { if (it == oldKey) newKey else it }.distinct()
        }
    }

    // Drops the given keys from every profile's include list
    // (nodes or a whole source deleted). Profiles left with no
    // keys keep an empty list; the Go side treats that as no-op.
    fun removeIncludeKeys(
        include: Map<String, List<String>>,
        removed: Set<String>,
    ): Map<String, List<String>> {
        if (removed.isEmpty())
            return include

        return include.mapValues { (_, keys) ->
            keys.filter { it !in removed }
        }
    }

    // Subscription refresh: keys of nodes that vanished from the
    // refreshed subscription are cleaned out of include, keys of
    // nodes still present stay. Exact key sets are passed in
    // because names may contain "|" and prefix matching would be
    // ambiguous.
    fun cleanRefreshedInclude(
        include: Map<String, List<String>>,
        oldKeys: Set<String>,
        newKeys: Set<String>,
    ): Map<String, List<String>> =
        removeIncludeKeys(include, oldKeys - newKeys)

    // Select page: with several sources, a source with many nodes
    // starts collapsed so the page stays scannable.
    fun defaultCollapsed(sourceCount: Int, nodeCount: Int): Boolean =
        sourceCount > 1 && nodeCount > 30

    fun positionAfter(groupName: String): String = "after:$groupName"

    fun afterGroup(position: String?): String? =
        position?.takeIf { it.startsWith("after:") }
            ?.removePrefix("after:")
            ?.takeIf { it.isNotEmpty() }

    // First http(s) URL in clipboard text, trailing punctuation
    // trimmed. Null when the clipboard holds no link, in which
    // case nothing is filled in.
    fun extractUrl(text: String?): String? {
        if (text.isNullOrBlank())
            return null

        val match = Regex(
            "https?://[^\\s\"'<>，。；：、！？《》【】（）]+",
            RegexOption.IGNORE_CASE,
        ).find(text) ?: return null

        return match.value.trimEnd(',', ';', ')', ']', '}', '。', '，')
            .takeIf { it.length > "https://".length }
    }

    // Delay label shared by both extra-node pages. tested=false
    // means never tested (blank in the proxy list, explicit here);
    // a tested node with delay 0 timed out.
    fun delayText(tested: Boolean, delay: Int): String = when {
        !tested -> "未测"
        delay <= 0 -> "超时"
        else -> "${delay}ms"
    }

    // The injected group is named 额外节点, or 额外节点（额外） /
    // 额外节点（额外）-2 when the profile already uses the plain
    // name (uniqueExtraName in process.go).
    fun isExtraGroupName(name: String): Boolean =
        name == "额外节点" ||
            Regex("额外节点（额外）(-\\d+)?").matches(name)

    // Injected nodes whose name clashes with a profile proxy get
    // the same （额外） suffix; strip it to match a kernel member
    // back to the stored node name.
    fun baseNodeName(memberName: String): String =
        memberName.replace(Regex("（额外）(-\\d+)?$"), "")
}
