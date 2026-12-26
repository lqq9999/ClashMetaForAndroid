package com.github.kr328.clash.design.store

import java.net.URLDecoder
import java.net.URLEncoder

// Automatic flag prefix for proxy display names (v21, from the
// FlClash mod). Only the display name changes; the real proxy
// name used everywhere else is untouched. Detection is by name
// keywords for 30 regions; nodes whose name says nothing fall
// back to the cached exit-IP country code (looked up through the
// node itself, see ExitGeoFormat). A manual choice per profile + proxy
// (a region code, or NONE for "no flag") always wins over
// detection and is stored in UiStore, so WebDAV backup carries it.
object ProxyFlags {
    const val NONE = "NONE"

    class Region(
        val code: String,
        val label: String,
        val keywords: List<String>,
    ) {
        val flag: String
            get() = flagEmoji(code)
    }

    // Order matters: more specific names first (e.g. 香港 before
    // 中国, 台湾 before 中国, 印度尼西亚 before 印度), so the
    // first keyword hit wins.
    val REGIONS = listOf(
        Region("HK", "香港", listOf("香港", "hong kong", "hongkong", "hk")),
        Region("TW", "台湾", listOf("台湾", "台灣", "taiwan", "tw")),
        Region("JP", "日本", listOf("日本", "东京", "大阪", "japan", "tokyo", "osaka", "jp")),
        Region("KR", "韩国", listOf("韩国", "韓國", "首尔", "korea", "seoul", "kr")),
        Region("SG", "新加坡", listOf("新加坡", "狮城", "singapore", "sg")),
        Region("US", "美国", listOf("美国", "美國", "洛杉矶", "纽约", "硅谷", "america", "united states", "los angeles", "new york", "us", "usa")),
        Region("GB", "英国", listOf("英国", "英國", "伦敦", "britain", "london", "uk", "gb")),
        Region("DE", "德国", listOf("德国", "德國", "法兰克福", "germany", "frankfurt", "de")),
        Region("FR", "法国", listOf("法国", "法國", "巴黎", "france", "paris", "fr")),
        Region("NL", "荷兰", listOf("荷兰", "荷蘭", "阿姆斯特丹", "netherlands", "amsterdam", "nl")),
        Region("CA", "加拿大", listOf("加拿大", "多伦多", "温哥华", "canada", "toronto", "vancouver", "ca")),
        Region("AU", "澳大利亚", listOf("澳大利亚", "澳洲", "悉尼", "墨尔本", "australia", "sydney", "melbourne", "au")),
        Region("ID", "印度尼西亚", listOf("印度尼西亚", "印尼", "雅加达", "indonesia", "jakarta", "id")),
        Region("IN", "印度", listOf("印度", "孟买", "india", "mumbai", "in")),
        Region("TH", "泰国", listOf("泰国", "泰國", "曼谷", "thailand", "bangkok", "th")),
        Region("VN", "越南", listOf("越南", "胡志明", "vietnam", "vn")),
        Region("PH", "菲律宾", listOf("菲律宾", "菲律賓", "马尼拉", "philippines", "manila", "ph")),
        Region("MY", "马来西亚", listOf("马来西亚", "馬來西亞", "吉隆坡", "malaysia", "my")),
        Region("RU", "俄罗斯", listOf("俄罗斯", "俄羅斯", "莫斯科", "russia", "moscow", "ru")),
        Region("TR", "土耳其", listOf("土耳其", "伊斯坦布尔", "turkey", "istanbul", "tr")),
        Region("AE", "阿联酋", listOf("阿联酋", "迪拜", "dubai", "uae", "ae")),
        Region("BR", "巴西", listOf("巴西", "圣保罗", "brazil", "br")),
        Region("AR", "阿根廷", listOf("阿根廷", "argentina", "ar")),
        Region("MX", "墨西哥", listOf("墨西哥", "mexico", "mx")),
        Region("ES", "西班牙", listOf("西班牙", "马德里", "spain", "madrid", "es")),
        Region("IT", "意大利", listOf("意大利", "米兰", "italy", "milan", "it")),
        Region("CH", "瑞士", listOf("瑞士", "苏黎世", "switzerland", "zurich", "ch")),
        Region("SE", "瑞典", listOf("瑞典", "斯德哥尔摩", "sweden", "stockholm", "se")),
        Region("PL", "波兰", listOf("波兰", "波蘭", "华沙", "poland", "warsaw", "pl")),
        Region("UA", "乌克兰", listOf("乌克兰", "烏克蘭", "基辅", "ukraine", "kyiv", "ua")),
    )

    fun region(code: String?): Region? =
        REGIONS.firstOrNull { it.code == code }

    fun flagEmoji(code: String): String {
        if (code.length != 2)
            return ""

        val upper = code.uppercase()
        val first = 0x1F1E6 + (upper[0] - 'A')
        val second = 0x1F1E6 + (upper[1] - 'A')

        return String(Character.toChars(first)) +
            String(Character.toChars(second))
    }

    // True when the name already starts with a flag emoji (two
    // regional indicator symbols), so no second flag is added.
    fun hasFlagPrefix(name: String): Boolean {
        val trimmed = name.trimStart()
        if (trimmed.length < 4)
            return false

        val first = trimmed.codePointAt(0)
        val second = trimmed.codePointAt(Character.charCount(first))

        return first in 0x1F1E6..0x1F1FF && second in 0x1F1E6..0x1F1FF
    }

    // Region code detected from the name, or null. Chinese and
    // full English names match as substrings; two/three-letter
    // codes only match as whole tokens, so "US" inside another
    // word (e.g. "PLUS") does not flag a node as American.
    fun detect(name: String): String? {
        val lower = name.lowercase()
        val tokens = lower.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }

        for (region in REGIONS) {
            for (keyword in region.keywords) {
                val matched = if (keyword.length <= 3 &&
                    keyword.all { it in 'a'..'z' }
                ) {
                    keyword in tokens
                } else {
                    keyword in lower
                }

                if (matched)
                    return region.code
            }
        }

        return null
    }

    // Effective flag code for display: manual override first
    // (NONE means explicitly no flag), then name detection when
    // auto-flag is on for the profile, then the cached exit-IP
    // country code for names that say nothing. A manual choice
    // is never overwritten by a lookup result.
    fun effectiveCode(
        name: String,
        manualOverride: String?,
        autoEnabled: Boolean,
        exitCountryCode: String? = null,
    ): String? = when {
        manualOverride == NONE -> null
        manualOverride != null -> manualOverride
        autoEnabled -> detect(name)
            ?: exitCountryCode?.takeIf { it.length == 2 }
        else -> null
    }

    // Display name with flag prefix. Names that already carry a
    // flag keep it as-is unless a manual region was chosen.
    fun displayName(
        name: String,
        manualOverride: String?,
        autoEnabled: Boolean,
        exitCountryCode: String? = null,
    ): String {
        val code = effectiveCode(
            name, manualOverride, autoEnabled, exitCountryCode
        ) ?: return name

        if (manualOverride == null && hasFlagPrefix(name))
            return name

        val flag = flagEmoji(code)

        return if (flag.isEmpty()) name else "$flag $name"
    }
}

// Persisted manual flag choices, per profile + proxy:
// "uuid|urlEncode(name)=CODE;..." where CODE is a region code or
// ProxyFlags.NONE. Lives in ui.xml, so WebDAV backup carries it.
object FlagOverrideFormat {
    fun parse(raw: String): Map<String, String> {
        val result = mutableMapOf<String, String>()

        for (entry in raw.split(';')) {
            val parts = entry.split('=', limit = 2)

            if (parts.size == 2 && parts[0].isNotEmpty() &&
                parts[1].isNotEmpty()
            ) {
                result[parts[0]] = parts[1]
            }
        }

        return result
    }

    fun serialize(entries: Map<String, String>): String =
        entries.entries.joinToString(";") { (key, code) -> "$key=$code" }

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
}
