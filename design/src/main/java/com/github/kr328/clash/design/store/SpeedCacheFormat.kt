package com.github.kr328.clash.design.store

import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

// One stored real-speed result: peak MB/s and when it was measured.
class SpeedCacheEntry(val mbps: Double, val lastTestAt: Long)

// Pure encode/decode for the persisted speed cache, mirroring the
// delay cache format: "uuid|urlEncode(name)=mbps:lastTestAt,..."
// in least-recently-updated order. Kept free of Android types so
// the format can be sample-tested on a plain JVM.
object SpeedCacheFormat {
    const val LIMIT = 3000

    fun key(profileUuid: String, name: String): String =
        "$profileUuid|" + URLEncoder.encode(name, "UTF-8")

    // Proxy name for a cache key of this profile, null when the key
    // belongs to another profile or cannot be decoded.
    fun nameOf(key: String, profileUuid: String): String? {
        val prefix = "$profileUuid|"

        if (!key.startsWith(prefix))
            return null

        return try {
            URLDecoder.decode(key.removePrefix(prefix), "UTF-8")
        } catch (e: Exception) {
            null
        }
    }

    fun parse(raw: String): LinkedHashMap<String, SpeedCacheEntry> {
        val result = LinkedHashMap<String, SpeedCacheEntry>()

        for (entry in raw.split(',')) {
            val parts = entry.split('=', limit = 2)

            if (parts.size != 2)
                continue

            val values = parts[1].split(':', limit = 2)
            val mbps = values.getOrNull(0)?.toDoubleOrNull()
            val lastTestAt = values.getOrNull(1)?.toLongOrNull()

            if (mbps != null && mbps >= 0 && lastTestAt != null)
                result[parts[0]] = SpeedCacheEntry(mbps, lastTestAt)
        }

        return result
    }

    fun serialize(entries: Map<String, SpeedCacheEntry>): String =
        entries.entries.joinToString(",") { (key, entry) ->
            "$key=${String.format(Locale.US, "%.3f", entry.mbps)}:${entry.lastTestAt}"
        }

    // Merge updates that are newer than what is cached, moving them
    // to the newest end and evicting the eldest past the limit.
    // Returns true when anything changed.
    fun merge(
        entries: LinkedHashMap<String, SpeedCacheEntry>,
        profileUuid: String,
        updates: Map<String, SpeedCacheEntry>,
        limit: Int = LIMIT
    ): Boolean {
        var changed = false

        for ((name, entry) in updates) {
            val key = key(profileUuid, name)
            val existing = entries[key]

            if (existing == null || entry.lastTestAt > existing.lastTestAt) {
                entries.remove(key)
                entries[key] = entry
                changed = true
            }
        }

        if (!changed)
            return false

        while (entries.size > limit) {
            val eldest = entries.keys.iterator().next()

            entries.remove(eldest)
        }

        return true
    }
}

// Download window choices for the real speed test, stored per
// profile. Anything outside the list falls back to the default.
object SpeedTestDuration {
    val OPTIONS_SEC = listOf(5, 8, 12, 20)
    const val DEFAULT_SEC = 8

    fun sanitize(sec: Int): Int =
        if (sec in OPTIONS_SEC) sec else DEFAULT_SEC
}
