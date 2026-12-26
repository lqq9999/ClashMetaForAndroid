package com.github.kr328.clash.design.store

import java.net.URLDecoder
import java.net.URLEncoder

// Proxy list sort modes (v21). One global choice for every group,
// except the all-nodes group, which always keeps the configured
// order. The legacy ProxySort values migrate onto Default / Delay /
// Name so an existing choice survives the upgrade.
enum class ProxySortMode {
    Combined,
    PinnedCombined,
    Delay,
    Speed,
    Default,
    Name;

    companion object {
        fun fromName(name: String?): ProxySortMode? =
            values().firstOrNull { it.name == name }

        // Legacy core ProxySort name -> new mode. Unknown values
        // (including empty, i.e. never migrated) return null.
        fun fromLegacy(legacyName: String?): ProxySortMode? = when (legacyName) {
            "Default" -> Default
            "Delay" -> Delay
            "Title" -> Name
            else -> null
        }
    }
}

// One real proxy as the ranking logic sees it. speedMbps is the
// stored real-download result; it only counts as known while fresh
// (see ProxyRanking.SPEED_FRESH_MS). A stale, failed or never
// measured speed is unknown for ranking, even though a stale value
// is still shown on the card, faded.
data class RankNode(
    val name: String,
    val delay: Int,
    val tested: Boolean,
    val speedMbps: Double? = null,
    val speedAt: Long = 0,
) {
    val alive: Boolean
        get() = tested && delay < 65535

    fun knownSpeed(now: Long): Double? {
        val speed = speedMbps ?: return null

        if (speedAt <= 0 || speedAt > now)
            return null

        return if (now - speedAt <= ProxyRanking.SPEED_FRESH_MS) speed else null
    }
}

// Combined delay+speed ranking, shared by the combined sort modes
// and by combined auto-selection so the order on screen and the
// node auto-selection picks always agree.
//
// Algorithm (same shape as the FlClash mod): among alive nodes the
// delay tier is delay <= max(300ms, fastest delay x 2). Inside the
// tier the fastest real speed wins, except nodes within 10% speed
// of each other are ordered by delay. Unknown speeds (never
// measured, failed, or older than 7 days) are estimated as the
// median known speed inside the tier, so an unmeasured node sits
// in the middle of the tier instead of first or last. Alive nodes
// outside the tier follow by delay; dead and untested nodes go
// last. With no known speed anywhere the tier is just delay order.
object ProxyRanking {
    const val SPEED_FRESH_MS = 7L * 24 * 60 * 60 * 1000
    const val COMBINED_COOLDOWN_MS = 10L * 60 * 1000

    fun combinedOrder(nodes: List<RankNode>, now: Long): List<RankNode> {
        val alive = nodes.filter { it.alive }
        val rest = nodes.filter { !it.alive }
            .sortedWith(
                // Tested-and-dead before never-tested; both last.
                compareBy<RankNode> { if (it.tested) 0 else 1 }
                    .thenBy { it.name.lowercase() }
            )

        if (alive.isEmpty())
            return rest

        val fastestDelay = alive.minOf { it.delay }
        val tierLimit = maxOf(300, fastestDelay * 2)
        val tier = alive.filter { it.delay <= tierLimit }
        val outside = alive.filter { it.delay > tierLimit }
            .sortedWith(compareBy<RankNode> { it.delay }.thenBy { it.name.lowercase() })

        return orderTier(tier, now) + outside + rest
    }

    // Effective speed per node inside one tier: known speed, or the
    // tier median estimate for unknown ones. Empty when the tier
    // has no known speed at all.
    fun effectiveSpeeds(tier: List<RankNode>, now: Long): Map<String, Double> {
        val known = tier.mapNotNull { it.knownSpeed(now) }.sorted()

        if (known.isEmpty())
            return emptyMap()

        val median = if (known.size % 2 == 1) {
            known[known.size / 2]
        } else {
            (known[known.size / 2 - 1] + known[known.size / 2]) / 2
        }

        return tier.associate { it.name to (it.knownSpeed(now) ?: median) }
    }

    private fun orderTier(tier: List<RankNode>, now: Long): List<RankNode> {
        val effective = effectiveSpeeds(tier, now)

        if (effective.isEmpty()) {
            return tier.sortedWith(
                compareBy<RankNode> { it.delay }.thenBy { it.name.lowercase() }
            )
        }

        // Speed descending, then bucket: nodes within 10% of the
        // bucket's fastest speed are re-ordered by delay. Bucketing
        // (instead of a pairwise 10% comparator) keeps the order
        // transitive, which sort requires.
        val bySpeed = tier.sortedWith(
            compareByDescending<RankNode> { effective[it.name] ?: 0.0 }
                .thenBy { it.delay }
                .thenBy { it.name.lowercase() }
        )

        val result = mutableListOf<RankNode>()
        var index = 0

        while (index < bySpeed.size) {
            val topSpeed = effective[bySpeed[index].name] ?: 0.0
            var end = index + 1

            while (end < bySpeed.size &&
                (effective[bySpeed[end].name] ?: 0.0) >= topSpeed * 0.9
            ) {
                end++
            }

            result += bySpeed.subList(index, end).sortedWith(
                compareBy<RankNode> { it.delay }.thenBy { it.name.lowercase() }
            )
            index = end
        }

        return result
    }

    // The node combined selection would pick, or null when there is
    // nothing to base a pick on: no alive node, or no known speed
    // among the alive nodes (a whole group without speed results
    // is never auto-pinned / auto-switched).
    fun combinedBest(nodes: List<RankNode>, now: Long): RankNode? {
        val alive = nodes.filter { it.alive }

        if (alive.none { it.knownSpeed(now) != null })
            return null

        return combinedOrder(nodes, now).firstOrNull { it.alive }
    }

    // Is [best] clearly better than [current], enough to switch
    // automatically? A dead or untested current always loses. A
    // current outside the delay tier loses to a tier node. Inside
    // the tier the winner needs either 25% more effective speed
    // without a much worse delay, or 40% less delay without giving
    // up more than 10% speed. Anything closer keeps the current
    // node, so auto-selection does not flap between near-equals.
    fun clearlyBetter(
        current: RankNode,
        best: RankNode,
        nodes: List<RankNode>,
        now: Long,
    ): Boolean {
        if (current.name == best.name)
            return false

        if (!current.alive)
            return best.alive

        if (!best.alive)
            return false

        val alive = nodes.filter { it.alive }
        val tierLimit = maxOf(300, alive.minOf { it.delay } * 2)

        if (current.delay > tierLimit && best.delay <= tierLimit)
            return true

        val tier = alive.filter { it.delay <= tierLimit }
        val effective = effectiveSpeeds(tier, now)
        val currentSpeed = effective[current.name] ?: current.knownSpeed(now)
        val bestSpeed = effective[best.name] ?: best.knownSpeed(now)

        if (currentSpeed == null || bestSpeed == null)
            return false

        val muchFaster = bestSpeed >= currentSpeed * 1.25 &&
            best.delay <= maxOf(current.delay + 100, (current.delay * 1.5).toInt())
        val muchLowerDelay = best.delay <= current.delay * 0.6 &&
            bestSpeed >= currentSpeed * 0.9

        return muchFaster || muchLowerDelay
    }

    // Sort real nodes by [mode]. [pinned] is the manual top-pin
    // list for the group: pinned nodes stay fixed at the front in
    // list order in every mode, the rest sorts by [mode] behind
    // them (combined for PinnedCombined). Hide-timeout exemption
    // for pinned nodes is separate (see visibleAfterHide).
    // Default keeps the input (configured) order for the rest.
    fun sortNodes(
        mode: ProxySortMode,
        nodes: List<RankNode>,
        pinned: List<String>,
        now: Long,
    ): List<RankNode> {
        if (pinned.isNotEmpty()) {
            val byName = nodes.associateBy { it.name }
            val pinnedNodes = pinned.mapNotNull { byName[it] }
            val pinnedNames = pinnedNodes.map { it.name }.toSet()
            val rest = nodes.filter { it.name !in pinnedNames }
            val restMode = if (mode == ProxySortMode.PinnedCombined) {
                ProxySortMode.Combined
            } else {
                mode
            }

            return pinnedNodes + sortNodes(restMode, rest, emptyList(), now)
        }

        return when (mode) {
        ProxySortMode.Default -> nodes
        ProxySortMode.Name -> nodes.sortedBy { it.name.lowercase() }
        ProxySortMode.Delay -> nodes.sortedWith(
            compareBy<RankNode> {
                when {
                    it.alive -> 0
                    !it.tested -> 1
                    else -> 2
                }
            }.thenBy { if (it.alive) it.delay else 0 }
                .thenBy { it.name.lowercase() }
        )
        // Alive nodes first (fresh speed, then stale, then
        // unknown), dead/untested last however fast they once were.
        ProxySortMode.Speed -> nodes.sortedWith(
            compareBy<RankNode> {
                when {
                    it.alive && it.knownSpeed(now) != null -> 0
                    it.alive && it.speedMbps != null -> 1
                    it.alive -> 2
                    else -> 3
                }
            }.thenByDescending { it.speedMbps ?: 0.0 }
                .thenBy { if (it.alive) it.delay else Int.MAX_VALUE }
                .thenBy { it.name.lowercase() }
        )
        ProxySortMode.Combined,
        ProxySortMode.PinnedCombined -> combinedOrder(nodes, now)
        }
    }

    // Hide-timeout filter over node names: tested-and-timed-out
    // nodes hide, except manually top-pinned ones, which stay
    // visible in every sort mode. Sub-groups and built-ins are
    // handled by the caller (never hidden) and are not in [nodes].
    fun visibleAfterHide(
        nodes: List<RankNode>,
        hideTimeout: Boolean,
        pinned: Set<String>,
    ): List<RankNode> {
        if (!hideTimeout)
            return nodes

        return nodes.filter { node ->
            node.name in pinned || !(node.tested && node.delay >= 65535)
        }
    }

    // Case-insensitive substring filter for the proxy page search.
    // Applied last, after hide/sort, so it cannot disturb either.
    fun matchesSearch(name: String, title: String, query: String): Boolean {
        val trimmed = query.trim()

        if (trimmed.isEmpty())
            return true

        return name.contains(trimmed, ignoreCase = true) ||
            title.contains(trimmed, ignoreCase = true)
    }
}

// Persisted manual top-pin lists, per profile + group:
// "uuid|urlEncode(group)=urlEncode(name),urlEncode(name);..."
// Lives in ui.xml, so WebDAV backup carries it.
object ManualPinFormat {
    fun parse(raw: String): Map<String, List<String>> {
        val result = mutableMapOf<String, List<String>>()

        for (entry in raw.split(';')) {
            val parts = entry.split('=', limit = 2)

            if (parts.size != 2 || parts[0].isEmpty())
                continue

            val names = parts[1].split(',')
                .filter { it.isNotEmpty() }
                .mapNotNull { decode(it) }

            if (names.isNotEmpty())
                result[parts[0]] = names
        }

        return result
    }

    fun serialize(entries: Map<String, List<String>>): String =
        entries.entries
            .filter { it.value.isNotEmpty() }
            .joinToString(";") { (key, names) ->
                key + "=" + names.joinToString(",") { encode(it) }
            }

    fun key(profileUuid: String, group: String): String =
        "$profileUuid|" + encode(group)

    private fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8")

    private fun decode(value: String): String? = try {
        URLDecoder.decode(value, "UTF-8")
    } catch (e: Exception) {
        null
    }
}

// Persisted combined-selection bookkeeping, per profile + group:
// "uuid|urlEncode(group)=urlEncode(autoPinnedNode):lastSwitchAt;..."
// The node is the one combined selection pinned in a url-test /
// fallback group (empty for selector groups, where only the
// cooldown time matters). A fixed node that differs from this
// record is a manual pin and is never overridden.
object AutoPinFormat {
    class Entry(val node: String, val lastSwitchAt: Long)

    fun parse(raw: String): Map<String, Entry> {
        val result = mutableMapOf<String, Entry>()

        for (entry in raw.split(';')) {
            val parts = entry.split('=', limit = 2)

            if (parts.size != 2 || parts[0].isEmpty())
                continue

            val values = parts[1].split(':', limit = 2)
            val node = values.getOrNull(0)?.let { decode(it) } ?: continue
            val lastSwitchAt = values.getOrNull(1)?.toLongOrNull() ?: continue

            result[parts[0]] = Entry(node, lastSwitchAt)
        }

        return result
    }

    fun serialize(entries: Map<String, Entry>): String =
        entries.entries.joinToString(";") { (key, entry) ->
            key + "=" + encode(entry.node) + ":" + entry.lastSwitchAt
        }

    fun key(profileUuid: String, group: String): String =
        "$profileUuid|" + encode(group)

    private fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8")

    private fun decode(value: String): String? = try {
        URLDecoder.decode(value, "UTF-8")
    } catch (e: Exception) {
        null
    }
}
