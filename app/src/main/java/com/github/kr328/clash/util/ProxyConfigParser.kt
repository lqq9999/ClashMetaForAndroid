package com.github.kr328.clash.util

import android.util.Base64
import java.net.URLEncoder

// Reads one proxy's full parameters out of a profile config (or a
// provider cache file) for the node-info dialog. The kernel only
// reports name/type/delay, so the subscription YAML is the source
// of truth for server/port/credentials. This is a deliberately
// small parser for the proxies list shape (block style and flow
// style), not a general YAML parser: nested maps flatten to
// dotted keys, lists join with commas. Provider proxies are
// found by scanning the provider cache files the same way; a
// node that is in neither simply has no parameter rows.
object ProxyConfigParser {
    val SENSITIVE_KEYS = setOf(
        "password", "uuid", "token", "private-key", "pre-shared-key",
        "auth", "username", "psk", "key", "secret",
        "authorization", "cookie",
    )

    fun isSensitive(key: String): Boolean {
        val leaf = key.substringAfterLast('.').lowercase()

        // Contains-password covers obfs-password and friends.
        return leaf in SENSITIVE_KEYS || "password" in leaf
    }

    // Parameters of the named proxy, or null when the proxies
    // list has no such entry. Key order follows the file, with
    // name/type/server/port moved first by the caller if wanted.
    fun parseProxyParams(yaml: String, name: String): Map<String, String>? {
        val lines = yaml.lines()
        var inProxies = false
        var proxiesIndent = 0
        var current: MutableMap<String, String>? = null
        var currentIndent = -1
        var keyPath = mutableListOf<Pair<Int, String>>()

        fun finish(): Map<String, String>? =
            current?.takeIf { it["name"] == name }

        for (rawLine in lines) {
            val line = rawLine.trimEnd()
            val trimmed = line.trim()

            if (trimmed.isEmpty() || trimmed.startsWith("#"))
                continue

            val indent = line.length - line.trimStart().length

            if (!inProxies) {
                if (trimmed == "proxies:" || trimmed.startsWith("proxies: ")) {
                    inProxies = true
                    proxiesIndent = indent
                }
                continue
            }

            // A new top-level key ends the proxies list.
            if (indent <= proxiesIndent && !trimmed.startsWith("-")) {
                finish()?.let { return it }
                current = null
                inProxies = trimmed == "proxies:"
                if (inProxies)
                    proxiesIndent = indent
                continue
            }

            if (trimmed.startsWith("- ") || trimmed == "-") {
                // New list entry. Entries of nested lists (e.g.
                // alpn) are deeper than the proxy entries.
                if (current == null || indent <= currentIndent) {
                    finish()?.let { return it }
                    current = mutableMapOf()
                    currentIndent = indent
                    keyPath = mutableListOf()

                    val rest = trimmed.removePrefix("-").trim()

                    if (rest.startsWith("{")) {
                        parseFlowMap(rest)?.let { flow ->
                            current?.putAll(flow)
                        }
                    } else if (rest.isNotEmpty()) {
                        putKeyValue(current, keyPath, indent + 2, rest)
                    }
                    continue
                }
            }

            val map = current ?: continue

            if (trimmed.startsWith("-")) {
                // Nested list item under the last key.
                val value = unquote(trimmed.removePrefix("-").trim())
                val key = keyPath.joinToString(".") { it.second }
                    .takeIf { it.isNotEmpty() }

                if (key != null && value.isNotEmpty()) {
                    val existing = map[key]
                    map[key] = if (existing.isNullOrEmpty()) {
                        value
                    } else {
                        "$existing,$value"
                    }
                }
                continue
            }

            putKeyValue(map, keyPath, indent, trimmed)
        }

        return finish()
    }

    private fun putKeyValue(
        map: MutableMap<String, String>?,
        keyPath: MutableList<Pair<Int, String>>,
        indent: Int,
        text: String,
    ) {
        if (map == null)
            return

        val colon = findKeyColon(text)

        if (colon < 0)
            return

        val key = unquote(text.substring(0, colon).trim())
        val value = text.substring(colon + 1).trim()

        while (keyPath.isNotEmpty() && keyPath.last().first >= indent)
            keyPath.removeAt(keyPath.lastIndex)

        val fullKey = (keyPath.map { it.second } + key).joinToString(".")

        if (value.isEmpty()) {
            // Nested map or list follows; remember the path.
            keyPath.add(indent to key)
            map.putIfAbsent(fullKey, "")
        } else if (value.startsWith("{")) {
            parseFlowMap(value)?.forEach { (k, v) ->
                map["$fullKey.$k"] = v
            }
        } else if (value.startsWith("[")) {
            map[fullKey] = value.trim('[', ']')
                .split(',')
                .map { unquote(it.trim()) }
                .filter { it.isNotEmpty() }
                .joinToString(",")
        } else {
            map[fullKey] = unquote(stripComment(value))
        }
    }

    // Colon separating key and value: the first ": " or a trailing
    // colon, so values containing colons (URLs, IPv6) survive.
    private fun findKeyColon(text: String): Int {
        var inSingle = false
        var inDouble = false

        for (i in text.indices) {
            when (text[i]) {
                '\'' -> if (!inDouble) inSingle = !inSingle
                '"' -> if (!inSingle) inDouble = !inDouble
                ':' -> if (!inSingle && !inDouble &&
                    (i == text.lastIndex || text[i + 1] == ' ')
                ) {
                    return i
                }
            }
        }

        return -1
    }

    private fun stripComment(value: String): String {
        if (value.startsWith("\"") || value.startsWith("'"))
            return value

        val hash = value.indexOf(" #")

        return if (hash >= 0) value.substring(0, hash).trim() else value
    }

    fun unquote(value: String): String {
        val trimmed = value.trim()

        return when {
            trimmed.length >= 2 && trimmed.first() == '"' &&
                trimmed.last() == '"' ->
                trimmed.substring(1, trimmed.lastIndex)
                    .replace("\\\"", "\"")
                    .replace("\\\\", "\\")
            trimmed.length >= 2 && trimmed.first() == '\'' &&
                trimmed.last() == '\'' ->
                trimmed.substring(1, trimmed.lastIndex)
                    .replace("''", "'")
            else -> trimmed
        }
    }

    // Flow-style map: {name: X, server: 1.2.3.4, ws-opts: {path: /}}
    // Nested maps flatten to dotted keys like the block parser.
    fun parseFlowMap(text: String): Map<String, String>? {
        val trimmed = text.trim()

        if (!trimmed.startsWith("{"))
            return null

        val result = mutableMapOf<String, String>()

        fun parseInto(body: String, prefix: String) {
            for (part in splitTopLevel(body)) {
                val colon = findKeyColon(part + " ")
                if (colon < 0)
                    continue

                val key = unquote(part.substring(0, colon).trim())
                val value = part.substring(colon + 1).trim()
                val fullKey = if (prefix.isEmpty()) key else "$prefix.$key"

                when {
                    value.startsWith("{") -> {
                        val inner = value.trim().removePrefix("{")
                            .removeSuffix("}")
                        parseInto(inner, fullKey)
                    }
                    value.startsWith("[") -> {
                        result[fullKey] = value.trim('[', ']')
                            .split(',')
                            .map { unquote(it.trim()) }
                            .filter { it.isNotEmpty() }
                            .joinToString(",")
                    }
                    else -> result[fullKey] = unquote(value)
                }
            }
        }

        parseInto(trimmed.removePrefix("{").removeSuffix("}"), "")

        return result.ifEmpty { null }
    }

    private fun splitTopLevel(body: String): List<String> {
        val parts = mutableListOf<String>()
        var depth = 0
        var inSingle = false
        var inDouble = false
        var start = 0

        for (i in body.indices) {
            when (body[i]) {
                '\'' -> if (!inDouble) inSingle = !inSingle
                '"' -> if (!inSingle) inDouble = !inDouble
                '{', '[' -> if (!inSingle && !inDouble) depth++
                '}', ']' -> if (!inSingle && !inDouble) depth--
                ',' -> if (!inSingle && !inDouble && depth == 0) {
                    parts.add(body.substring(start, i).trim())
                    start = i + 1
                }
            }
        }

        parts.add(body.substring(start).trim())

        return parts.filter { it.isNotEmpty() }
    }

    // Single-node share link for the common protocols, or null
    // when the type or required fields are not supported. The
    // link contains credentials: only build it on explicit user
    // action (copy button), never log or display it in full.
    fun buildShareLink(params: Map<String, String>): String? {
        val name = params["name"] ?: return null
        val server = params["server"] ?: return null
        val port = params["port"] ?: return null
        val type = params["type"]?.lowercase() ?: return null
        val encodedName = encode(name)
        val host = if (server.contains(':') && !server.startsWith("[")) {
            "[$server]"
        } else {
            server
        }

        fun query(pairs: List<Pair<String, String?>>): String {
            val present = pairs.filter { !it.second.isNullOrEmpty() }

            return if (present.isEmpty()) {
                ""
            } else {
                "?" + present.joinToString("&") {
                    "${it.first}=${encode(it.second!!)}"
                }
            }
        }

        return when (type) {
            "ss" -> {
                val cipher = params["cipher"] ?: return null
                val password = params["password"] ?: return null
                val userInfo = base64Url("$cipher:$password")

                "ss://$userInfo@$host:$port#$encodedName"
            }
            "vmess" -> {
                val uuid = params["uuid"] ?: return null
                val json = buildString {
                    append("{")
                    append("\"v\":\"2\",")
                    append("\"ps\":${jsonString(name)},")
                    append("\"add\":${jsonString(server)},")
                    append("\"port\":${jsonString(port)},")
                    append("\"id\":${jsonString(uuid)},")
                    append("\"aid\":${jsonString(params["alterId"] ?: "0")},")
                    append("\"scy\":${jsonString(params["cipher"] ?: "auto")},")
                    append("\"net\":${jsonString(params["network"] ?: "tcp")},")
                    append("\"type\":\"none\",")
                    append(
                        "\"host\":${jsonString(params["ws-opts.headers.Host"] ?: params["ws-opts.headers.host"] ?: "")},"
                    )
                    append("\"path\":${jsonString(params["ws-opts.path"] ?: "")},")
                    append(
                        "\"tls\":${jsonString(if (params["tls"] == "true") "tls" else "")},"
                    )
                    append("\"sni\":${jsonString(params["servername"] ?: "")}")
                    append("}")
                }

                "vmess://" + Base64.encodeToString(
                    json.toByteArray(Charsets.UTF_8), Base64.NO_WRAP
                )
            }
            "vless" -> {
                val uuid = params["uuid"] ?: return null
                val security = when {
                    params["reality-opts.public-key"] != null -> "reality"
                    params["tls"] == "true" -> "tls"
                    else -> "none"
                }
                val q = query(
                    listOf(
                        "encryption" to "none",
                        "security" to security,
                        "sni" to (params["servername"] ?: params["sni"]),
                        "fp" to params["client-fingerprint"],
                        "pbk" to params["reality-opts.public-key"],
                        "sid" to params["reality-opts.short-id"],
                        "flow" to params["flow"],
                        "type" to (params["network"] ?: "tcp"),
                        "host" to (params["ws-opts.headers.Host"]
                            ?: params["ws-opts.headers.host"]),
                        "path" to params["ws-opts.path"],
                        "serviceName" to params["grpc-opts.grpc-service-name"],
                    )
                )

                "vless://$uuid@$host:$port$q#$encodedName"
            }
            "trojan" -> {
                val password = params["password"] ?: return null
                val q = query(
                    listOf(
                        "sni" to (params["sni"] ?: params["servername"]),
                        "type" to (params["network"] ?: "tcp"),
                        "host" to (params["ws-opts.headers.Host"]
                            ?: params["ws-opts.headers.host"]),
                        "path" to params["ws-opts.path"],
                        "allowInsecure" to
                            if (params["skip-cert-verify"] == "true") "1" else null,
                    )
                )

                "trojan://${encode(password)}@$host:$port$q#$encodedName"
            }
            "hysteria2", "hy2" -> {
                val password = params["password"] ?: return null
                val q = query(
                    listOf(
                        "sni" to params["sni"],
                        "insecure" to
                            if (params["skip-cert-verify"] == "true") "1" else null,
                        "obfs" to params["obfs"],
                        "obfs-password" to params["obfs-password"],
                    )
                )

                "hysteria2://${encode(password)}@$host:$port$q#$encodedName"
            }

            "anytls" -> {
                val password = params["password"] ?: return null
                val q = query(
                    listOf(
                        "sni" to params["sni"],
                        "insecure" to
                            if (params["skip-cert-verify"] == "true") "1" else null,
                        "alpn" to params["alpn"],
                        "fp" to params["client-fingerprint"],
                    )
                )
                "anytls://${encode(password)}@$host:$port$q#$encodedName"
            }
            "tuic" -> {
                val uuid = params["uuid"] ?: return null
                val password = params["password"] ?: return null
                val q = query(
                    listOf(
                        "sni" to params["sni"],
                        "congestion_control" to params["congestion-controller"],
                        "udp_relay_mode" to params["udp-relay-mode"],
                        "allow_insecure" to
                            if (params["skip-cert-verify"] == "true") "1" else null,
                    )
                )

                "tuic://$uuid:${encode(password)}@$host:$port$q#$encodedName"
            }
            "socks5" -> {
                val user = params["username"]
                val password = params["password"]
                val auth = when {
                    user != null && password != null ->
                        "${encode(user)}:${encode(password)}@"
                    user != null -> "${encode(user)}@"
                    else -> ""
                }

                "socks5://$auth$host:$port#$encodedName"
            }
            "http" -> {
                val user = params["username"]
                val password = params["password"]
                val auth = when {
                    user != null && password != null ->
                        "${encode(user)}:${encode(password)}@"
                    user != null -> "${encode(user)}@"
                    else -> ""
                }
                val scheme = if (params["tls"] == "true") "https" else "http"

                "$scheme://$auth$host:$port#$encodedName"
            }
            else -> null
        }
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun base64Url(value: String): String =
        Base64.encodeToString(
            value.toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING
        )

    private fun jsonString(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
