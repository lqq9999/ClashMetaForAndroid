package com.github.kr328.clash.design.store

import java.net.URLDecoder
import java.net.URLEncoder

// Persisted exit-IP lookup results, per profile + proxy name:
// "uuid|urlEncode(name)=field~field~...;..." with every field
// URL-encoded, in least-recently-updated order and capped like
// the delay/speed caches. Lives in ui.xml, so WebDAV backup
// carries it. The cached country code also feeds automatic flag
// detection for nodes whose name says nothing (manual flag
// choices still win and are never overwritten by a lookup).
class ExitGeoEntry(
    val countryCode: String,
    val country: String,
    val city: String,
    val isp: String,
    val timezone: String,
    val ip: String,
    val cleanliness: String,
    val cleanDetail: String,
    val voteDetail: String,
    val checkedAt: Long,
)

object ExitGeoFormat {
    const val LIMIT = 1000

    fun key(profileUuid: String, name: String): String =
        "$profileUuid|" + URLEncoder.encode(name, "UTF-8")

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

    fun parse(raw: String): LinkedHashMap<String, ExitGeoEntry> {
        val result = LinkedHashMap<String, ExitGeoEntry>()

        for (entry in raw.split(';')) {
            val parts = entry.split('=', limit = 2)

            if (parts.size != 2 || parts[0].isEmpty())
                continue

            val fields = parts[1].split('~').map { field ->
                try {
                    URLDecoder.decode(field, "UTF-8")
                } catch (e: Exception) {
                    ""
                }
            }

            if (fields.size < 10)
                continue

            result[parts[0]] = ExitGeoEntry(
                countryCode = fields[0],
                country = fields[1],
                city = fields[2],
                isp = fields[3],
                timezone = fields[4],
                ip = fields[5],
                cleanliness = fields[6],
                cleanDetail = fields[7],
                voteDetail = fields[8],
                checkedAt = fields[9].toLongOrNull() ?: 0,
            )
        }

        return result
    }

    fun serialize(entries: Map<String, ExitGeoEntry>): String =
        entries.entries.joinToString(";") { (key, entry) ->
            val fields = listOf(
                entry.countryCode, entry.country, entry.city,
                entry.isp, entry.timezone, entry.ip,
                entry.cleanliness, entry.cleanDetail,
                entry.voteDetail, entry.checkedAt.toString(),
            ).joinToString("~") { URLEncoder.encode(it, "UTF-8") }

            "$key=$fields"
        }

    // Records results newer than what is cached, moving updated
    // entries to the newest end and evicting the eldest past the
    // cap. Returns true when anything changed.
    fun merge(
        entries: LinkedHashMap<String, ExitGeoEntry>,
        profileUuid: String,
        updates: Map<String, ExitGeoEntry>,
    ): Boolean {
        var changed = false

        for ((name, entry) in updates) {
            val key = key(profileUuid, name)
            val existing = entries[key]

            if (existing == null || entry.checkedAt >= existing.checkedAt) {
                entries.remove(key)
                entries[key] = entry
                changed = true
            }
        }

        while (entries.size > LIMIT) {
            entries.remove(entries.keys.iterator().next())
            changed = true
        }

        return changed
    }
}
