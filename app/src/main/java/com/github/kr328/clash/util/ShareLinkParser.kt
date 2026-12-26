package com.github.kr328.clash.util

import org.json.JSONArray
import org.json.JSONObject

// Parses proxy share links and pure-node subscriptions into
// mihomo proxy objects (the same shape the proxies: list of a
// profile uses), for the local extra-nodes store. Bad links are
// skipped, never thrown; duplicate names are the caller's
// problem (it renames on import). Uses org.json only -- the app
// module has no kotlinx-serialization -- and a hand-rolled
// base64 decoder because java.util.Base64 needs API 26 while
// minSdk is 21 (android.util.Base64 would work on device but
// not in JVM tests).
object ShareLinkParser {
    // nodes plus a user-facing explanation when nothing could be
    // extracted (e.g. the subscription only carries
    // proxy-providers, whose nodes live behind a remote URL and
    // cannot be lifted out as plain nodes).
    data class ExtractResult(
        val nodes: List<JSONObject>,
        val error: String? = null,
    )

    private val SCHEMES = listOf(
        "hysteria2", "anytls", "wireguard", "vmess", "vless", "trojan",
        "tuic", "socks5", "socks", "https", "http", "hy2", "wg", "ss",
    )
    private val LINK_REGEX = Regex(
        "(?i)\\b(" + SCHEMES.joinToString("|") + ")://[^\\s\"'<>]+"
    )

    // One link per line; a line may carry leading junk (list
    // markers, labels) -- the first link in the line is taken.
    fun parseLinks(text: String): List<JSONObject> {
        val result = mutableListOf<JSONObject>()
        for (line in text.lines()) {
            val match = LINK_REGEX.find(line.trim()) ?: continue
            parseLink(match.value)?.let { result.add(it) }
        }
        return result
    }

    // Extract plain nodes from subscription content of unknown
    // shape: Clash YAML (only the proxies: segment), a list of
    // share links (plain or embedded in other text), or base64
    // wrapping either of those (whole-content or per-line
    // blocks). A config whose nodes all sit behind
    // proxy-providers yields no nodes and a distinct error.
    fun extractNodes(content: String): ExtractResult {
        val text = content.trim()
        if (text.isEmpty())
            return ExtractResult(emptyList(), "内容为空")

        extractFromYaml(text)?.let { return it }

        val links = scanLinks(text)
        if (links.isNotEmpty())
            return ExtractResult(links)

        // Whole-content base64 (possibly line-wrapped).
        val compact = text.filter { !it.isWhitespace() }
        base64DecodeToString(compact)?.let { decoded ->
            if (decoded != text) {
                val inner = extractNodes(decoded)
                if (inner.nodes.isNotEmpty() || inner.error != null &&
                    inner.error != UNRECOGNIZED
                ) {
                    return inner
                }
            }
        }

        // Per-line base64 blocks, each decoding to link(s).
        val blockNodes = mutableListOf<JSONObject>()
        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.length < 16)
                continue
            val decoded = base64DecodeToString(trimmed) ?: continue
            blockNodes.addAll(scanLinks(decoded))
        }
        if (blockNodes.isNotEmpty())
            return ExtractResult(blockNodes)

        return ExtractResult(emptyList(), UNRECOGNIZED)
    }

    private const val UNRECOGNIZED =
        "没有识别到节点（支持分享链接、base64 订阅和 Clash 配置的 proxies 段）"

    private fun scanLinks(text: String): List<JSONObject> {
        val result = mutableListOf<JSONObject>()
        for (match in LINK_REGEX.findAll(text)) {
            parseLink(match.value.trimEnd(',', ';', ')', ']', '}'))
                ?.let { result.add(it) }
        }
        return result
    }

    // ---- single link ----

    private class LinkParts(
        val scheme: String,
        val userInfo: String?,
        val host: String,
        val portText: String?,
        val query: Map<String, String>,
        val name: String?,
        val body: String,
    )

    private fun splitLink(link: String): LinkParts? {
        val schemeEnd = link.indexOf("://")
        if (schemeEnd <= 0)
            return null
        val scheme = link.substring(0, schemeEnd).lowercase()
        var rest = link.substring(schemeEnd + 3)

        var name: String? = null
        val hash = rest.indexOf('#')
        if (hash >= 0) {
            name = percentDecode(rest.substring(hash + 1)).trim()
                .ifEmpty { null }
            rest = rest.substring(0, hash)
        }

        var query = emptyMap<String, String>()
        val question = rest.indexOf('?')
        if (question >= 0) {
            query = parseQuery(rest.substring(question + 1))
            rest = rest.substring(0, question)
        }

        // Drop any path after the authority.
        val authority = rest.substringBefore('/')

        var userInfo: String? = null
        var hostPort = authority
        val at = authority.lastIndexOf('@')
        if (at >= 0) {
            userInfo = authority.substring(0, at)
            hostPort = authority.substring(at + 1)
        }

        val host: String
        var portText: String? = null
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close < 0)
                return null
            host = hostPort.substring(1, close)
            val tail = hostPort.substring(close + 1)
            if (tail.startsWith(":"))
                portText = tail.substring(1)
        } else {
            val colon = hostPort.lastIndexOf(':')
            if (colon >= 0) {
                host = hostPort.substring(0, colon)
                portText = hostPort.substring(colon + 1)
            } else {
                host = hostPort
            }
        }

        return LinkParts(
            scheme, userInfo, percentDecode(host),
            portText?.ifEmpty { null }, query, name,
            link.substring(schemeEnd + 3),
        )
    }

    private fun parseLink(link: String): JSONObject? {
        return try {
            val parts = splitLink(link.trim()) ?: return null
            when (parts.scheme) {
                "ss" -> parseSs(parts)
                "vmess" -> parseVmess(parts)
                "vless" -> parseVless(parts)
                "trojan" -> parseTrojan(parts)
                "hysteria2", "hy2" -> parseHysteria2(parts)
                "anytls" -> parseAnyTls(parts)
                "tuic" -> parseTuic(parts)
                "socks5", "socks" -> parseSocksHttp(parts, tls = false)
                "http" -> parseSocksHttp(parts, tls = false, http = true)
                "https" -> parseSocksHttp(parts, tls = true, http = true)
                "wireguard", "wg" -> parseWireGuard(parts)
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    // Node skeleton with the fields every protocol shares; null
    // when host/port are unusable.
    private fun baseNode(
        parts: LinkParts,
        type: String,
        defaultPort: Int? = null,
    ): JSONObject? {
        if (parts.host.isEmpty())
            return null
        val port = parts.portText?.substringBefore(',')
            ?.substringBefore('-')?.toIntOrNull() ?: defaultPort
            ?: return null
        if (port !in 1..65535)
            return null

        val node = JSONObject()
        node.put("name", parts.name ?: "${parts.host}:$port")
        node.put("type", type)
        node.put("server", parts.host)
        node.put("port", port)
        return node
    }

    private fun parseSs(parts: LinkParts): JSONObject? {
        var effective = parts
        if (parts.userInfo == null) {
            // Legacy form: ss://base64(method:password@host:port)
            val decoded = base64DecodeToString(
                parts.body.substringBefore('#').substringBefore('?')
            ) ?: return null
            effective = splitLink("ss://$decoded") ?: return null
            if (parts.name != null && effective.name == null) {
                effective = LinkParts(
                    effective.scheme, effective.userInfo, effective.host,
                    effective.portText, effective.query, parts.name,
                    effective.body,
                )
            }
        }

        val userInfo = effective.userInfo ?: return null
        val credentials = if (userInfo.contains(':')) {
            percentDecode(userInfo)
        } else {
            base64DecodeToString(userInfo) ?: return null
        }
        val colon = credentials.indexOf(':')
        if (colon <= 0)
            return null

        val node = baseNode(effective, "ss") ?: return null
        node.put("cipher", credentials.substring(0, colon))
        node.put("password", credentials.substring(colon + 1))
        node.put("udp", true)

        effective.query["plugin"]?.let { plugin ->
            val fields = plugin.split(';')
            val pluginName = when (fields.firstOrNull()?.trim()) {
                "obfs-local", "simple-obfs" -> "obfs"
                "v2ray-plugin" -> "v2ray-plugin"
                else -> fields.firstOrNull()?.trim()
            }
            if (!pluginName.isNullOrEmpty()) {
                val opts = JSONObject()
                for (field in fields.drop(1)) {
                    val eq = field.indexOf('=')
                    if (eq > 0) {
                        val key = when (field.substring(0, eq).trim()) {
                            "obfs" -> "mode"
                            "obfs-host" -> "host"
                            else -> field.substring(0, eq).trim()
                        }
                        opts.put(key, field.substring(eq + 1).trim())
                    } else if (field.trim() == "tls") {
                        opts.put("tls", true)
                    }
                }
                node.put("plugin", pluginName)
                if (opts.length() > 0)
                    node.put("plugin-opts", opts)
            }
        }
        return node
    }

    private fun parseVmess(parts: LinkParts): JSONObject? {
        val decoded = base64DecodeToString(
            parts.body.substringBefore('#').trim()
        ) ?: return null
        val json = try {
            JSONObject(decoded)
        } catch (e: Exception) {
            return null
        }

        val server = json.optString("add").ifEmpty { return null }
        val port = json.optString("port").toIntOrNull()
            ?: json.optInt("port", 0).takeIf { it > 0 } ?: return null
        val uuid = json.optString("id").ifEmpty { return null }

        val node = JSONObject()
        node.put(
            "name",
            parts.name ?: json.optString("ps").ifEmpty { "$server:$port" }
        )
        node.put("type", "vmess")
        node.put("server", server)
        node.put("port", port)
        node.put("uuid", uuid)
        node.put("alterId", json.optString("aid").toIntOrNull() ?: 0)
        node.put("cipher", json.optString("scy").ifEmpty { "auto" })
        node.put("udp", true)

        val host = json.optString("host")
        val path = json.optString("path")
        when (json.optString("net").lowercase()) {
            "ws", "httpupgrade" -> {
                node.put("network", "ws")
                val opts = JSONObject()
                opts.put("path", path.ifEmpty { "/" })
                if (host.isNotEmpty())
                    opts.put("headers", JSONObject().put("Host", host))
                if (json.optString("net").lowercase() == "httpupgrade")
                    opts.put("v2ray-http-upgrade", true)
                node.put("ws-opts", opts)
            }
            "grpc" -> {
                node.put("network", "grpc")
                node.put(
                    "grpc-opts",
                    JSONObject().put("grpc-service-name", path)
                )
            }
            "h2" -> {
                node.put("network", "h2")
                val opts = JSONObject()
                if (host.isNotEmpty())
                    opts.put("host", JSONArray().put(host))
                opts.put("path", path.ifEmpty { "/" })
                node.put("h2-opts", opts)
            }
            "http" -> {
                node.put("network", "http")
                val opts = JSONObject()
                opts.put("method", "GET")
                opts.put("path", JSONArray().put(path.ifEmpty { "/" }))
                if (host.isNotEmpty()) {
                    opts.put(
                        "headers",
                        JSONObject().put("Host", JSONArray().put(host))
                    )
                }
                node.put("http-opts", opts)
            }
        }

        val tls = json.optString("tls")
        if (tls.equals("tls", true) || tls.equals("true", true)) {
            node.put("tls", true)
            val sni = json.optString("sni").ifEmpty { host }
            if (sni.isNotEmpty())
                node.put("servername", sni)
        }
        json.optString("alpn").takeIf { it.isNotEmpty() }?.let {
            node.put("alpn", JSONArray(it.split(',').map { s -> s.trim() }))
        }
        json.optString("fp").takeIf { it.isNotEmpty() }?.let {
            node.put("client-fingerprint", it)
        }
        if (json.optBoolean("allowInsecure") ||
            json.optString("allowInsecure") == "true"
        ) {
            node.put("skip-cert-verify", true)
        }
        return node
    }

    // Transport + TLS fields shared by vless/trojan links.
    private fun applyTransport(node: JSONObject, query: Map<String, String>) {
        when (query["type"]?.lowercase()) {
            "ws", "httpupgrade" -> {
                node.put("network", "ws")
                val opts = JSONObject()
                opts.put("path", query["path"]?.ifEmpty { "/" } ?: "/")
                query["host"]?.takeIf { it.isNotEmpty() }?.let {
                    opts.put("headers", JSONObject().put("Host", it))
                }
                if (query["type"]?.lowercase() == "httpupgrade")
                    opts.put("v2ray-http-upgrade", true)
                node.put("ws-opts", opts)
            }
            "grpc" -> {
                node.put("network", "grpc")
                node.put(
                    "grpc-opts",
                    JSONObject().put(
                        "grpc-service-name",
                        query["serviceName"] ?: query["service-name"] ?: ""
                    )
                )
            }
            "xhttp", "splithttp" -> {
                node.put("network", "xhttp")
                val opts = JSONObject()
                opts.put("path", query["path"]?.ifEmpty { "/" } ?: "/")
                query["host"]?.takeIf { it.isNotEmpty() }?.let {
                    opts.put("host", it)
                }
                query["mode"]?.takeIf { it.isNotEmpty() }?.let {
                    opts.put("mode", it)
                }
                node.put("xhttp-opts", opts)
            }
            "h2" -> {
                node.put("network", "h2")
                val opts = JSONObject()
                query["host"]?.takeIf { it.isNotEmpty() }?.let {
                    opts.put("host", JSONArray().put(it))
                }
                opts.put("path", query["path"]?.ifEmpty { "/" } ?: "/")
                node.put("h2-opts", opts)
            }
        }

        (query["sni"] ?: query["servername"] ?: query["peer"])
            ?.takeIf { it.isNotEmpty() }
            ?.let { node.put("servername", it) }
        query["fp"]?.takeIf { it.isNotEmpty() }
            ?.let { node.put("client-fingerprint", it) }
        query["alpn"]?.takeIf { it.isNotEmpty() }?.let {
            node.put("alpn", JSONArray(it.split(',').map { s -> s.trim() }))
        }
        if (isTruthy(query["allowInsecure"]) ||
            isTruthy(query["allow_insecure"]) ||
            isTruthy(query["insecure"])
        ) {
            node.put("skip-cert-verify", true)
        }
    }

    private fun parseVless(parts: LinkParts): JSONObject? {
        val uuid = parts.userInfo?.let { percentDecode(it) }
            ?.ifEmpty { null } ?: return null
        val node = baseNode(parts, "vless") ?: return null
        node.put("uuid", uuid)
        node.put("udp", true)

        val query = parts.query
        when (query["security"]?.lowercase()) {
            "tls" -> node.put("tls", true)
            "reality" -> {
                node.put("tls", true)
                val reality = JSONObject()
                query["pbk"]?.takeIf { it.isNotEmpty() }
                    ?.let { reality.put("public-key", it) }
                query["sid"]?.takeIf { it.isNotEmpty() }
                    ?.let { reality.put("short-id", it) }
                if (reality.length() > 0)
                    node.put("reality-opts", reality)
            }
        }
        query["flow"]?.takeIf { it.isNotEmpty() }
            ?.let { node.put("flow", it) }
        query["encryption"]?.takeIf {
            it.isNotEmpty() && !it.equals("none", true)
        }?.let { node.put("encryption", it) }
        applyTransport(node, query)
        return node
    }

    private fun parseTrojan(parts: LinkParts): JSONObject? {
        val password = parts.userInfo?.let { percentDecode(it) }
            ?.ifEmpty { null } ?: return null
        val node = baseNode(parts, "trojan") ?: return null
        node.put("password", password)
        node.put("udp", true)
        if (!parts.query["security"].equals("none", true))
            node.put("tls", true)
        applyTransport(node, parts.query)
        // Trojan links name the SNI field sni; mihomo wants sni
        // for trojan (servername also works, keep the link's).
        if (node.has("servername")) {
            node.put("sni", node.optString("servername"))
            node.remove("servername")
        }
        return node
    }

    private fun parseHysteria2(parts: LinkParts): JSONObject? {
        val password = parts.userInfo?.let { percentDecode(it) }
            ?.ifEmpty { null } ?: return null
        val node = baseNode(parts, "hysteria2") ?: return null
        node.put("password", password)

        // Port hopping: 443,8443 or 20000-30000 in the port slot,
        // or an mport query parameter.
        val ports = parts.query["mport"]
            ?: parts.portText?.takeIf { it.contains(',') || it.contains('-') }
        ports?.takeIf { it.isNotEmpty() }?.let { node.put("ports", it) }

        val query = parts.query
        query["sni"]?.takeIf { it.isNotEmpty() }
            ?.let { node.put("sni", it) }
        if (isTruthy(query["insecure"]) || isTruthy(query["allowInsecure"]))
            node.put("skip-cert-verify", true)
        query["obfs"]?.takeIf { it.isNotEmpty() }
            ?.let { node.put("obfs", it) }
        (query["obfs-password"] ?: query["obfsPassword"])
            ?.takeIf { it.isNotEmpty() }
            ?.let { node.put("obfs-password", it) }
        (query["pinSHA256"] ?: query["pinsha256"])
            ?.takeIf { it.isNotEmpty() }
            ?.let { node.put("fingerprint", it) }
        query["alpn"]?.takeIf { it.isNotEmpty() }?.let {
            node.put("alpn", JSONArray(it.split(',').map { s -> s.trim() }))
        }
        return node
    }


    private fun parseAnyTls(parts: LinkParts): JSONObject? {
        val password = parts.userInfo?.let { percentDecode(it) }
            ?.ifEmpty { null } ?: return null
        val node = baseNode(parts, "anytls") ?: return null
        node.put("password", password)
        node.put("udp", true)
        val query = parts.query
        (query["sni"] ?: query["servername"] ?: query["peer"])
            ?.takeIf { it.isNotEmpty() }?.let { node.put("sni", it) }
        if (isTruthy(query["insecure"]) || isTruthy(query["allowInsecure"]) ||
            isTruthy(query["allow_insecure"]))
            node.put("skip-cert-verify", true)
        query["alpn"]?.takeIf { it.isNotEmpty() }?.let {
            node.put("alpn", JSONArray(it.split(',').map { s -> s.trim() }))
        }
        (query["fp"] ?: query["client-fingerprint"])
            ?.takeIf { it.isNotEmpty() }
            ?.let { node.put("client-fingerprint", it) }
        (query["pinSHA256"] ?: query["fingerprint"])
            ?.takeIf { it.isNotEmpty() }
            ?.let { node.put("fingerprint", it) }
        return node
    }

    private fun parseTuic(parts: LinkParts): JSONObject? {
        val userInfo = parts.userInfo?.let { percentDecode(it) }
            ?: return null
        val colon = userInfo.indexOf(':')
        if (colon <= 0)
            return null
        val node = baseNode(parts, "tuic") ?: return null
        node.put("uuid", userInfo.substring(0, colon))
        node.put("password", userInfo.substring(colon + 1))

        val query = parts.query
        query["sni"]?.takeIf { it.isNotEmpty() }
            ?.let { node.put("sni", it) }
        (query["congestion_control"] ?: query["congestion-controller"])
            ?.takeIf { it.isNotEmpty() }
            ?.let { node.put("congestion-controller", it) }
        (query["udp_relay_mode"] ?: query["udp-relay-mode"])
            ?.takeIf { it.isNotEmpty() }
            ?.let { node.put("udp-relay-mode", it) }
        if (isTruthy(query["allow_insecure"]) ||
            isTruthy(query["allowInsecure"]) ||
            isTruthy(query["insecure"])
        ) {
            node.put("skip-cert-verify", true)
        }
        if (isTruthy(query["disable_sni"]) || isTruthy(query["disable-sni"]))
            node.put("disable-sni", true)
        if (isTruthy(query["reduce_rtt"]) || isTruthy(query["reduce-rtt"]))
            node.put("reduce-rtt", true)
        query["alpn"]?.takeIf { it.isNotEmpty() }?.let {
            node.put("alpn", JSONArray(it.split(',').map { s -> s.trim() }))
        }
        return node
    }

    private fun parseSocksHttp(
        parts: LinkParts,
        tls: Boolean,
        http: Boolean = false,
    ): JSONObject? {
        val node = baseNode(
            parts, if (http) "http" else "socks5"
        ) ?: return null
        if (!http)
            node.put("udp", true)
        if (tls)
            node.put("tls", true)

        parts.userInfo?.let { raw ->
            var credentials = percentDecode(raw)
            if (!credentials.contains(':')) {
                // Some clients base64 the whole user:password.
                base64DecodeToString(raw)?.takeIf {
                    it.contains(':') && it.all { c -> c.code in 32..126 }
                }?.let { credentials = it }
            }
            val colon = credentials.indexOf(':')
            if (colon >= 0) {
                node.put("username", credentials.substring(0, colon))
                node.put("password", credentials.substring(colon + 1))
            } else if (credentials.isNotEmpty()) {
                node.put("username", credentials)
            }
        }

        (parts.query["sni"] ?: parts.query["servername"])
            ?.takeIf { it.isNotEmpty() }
            ?.let { node.put("sni", it) }
        if (isTruthy(parts.query["allowInsecure"]) ||
            isTruthy(parts.query["insecure"])
        ) {
            node.put("skip-cert-verify", true)
        }
        return node
    }

    private fun parseWireGuard(parts: LinkParts): JSONObject? {
        // Query keys arrive in every casing/spelling; normalize
        // to lowercase for lookup.
        val query = parts.query.mapKeys { it.key.lowercase() }
        fun q(vararg keys: String): String? {
            for (key in keys) {
                query[key]?.takeIf { it.isNotEmpty() }?.let { return it }
                query["awg-$key"]?.takeIf { it.isNotEmpty() }
                    ?.let { return it }
            }
            return null
        }

        val privateKey = parts.userInfo?.let { percentDecode(it) }
            ?.takeIf { it.isNotEmpty() }
            ?: q("privatekey", "private-key", "private_key")
            ?: return null
        val publicKey = q(
            "publickey", "public-key", "public_key", "pubkey"
        ) ?: return null
        if (parts.host.isEmpty())
            return null

        val node = baseNode(parts, "wireguard", defaultPort = 51820)
            ?: return null
        node.put("private-key", privateKey)
        node.put("public-key", publicKey)
        node.put("udp", true)
        q("presharedkey", "preshared-key", "pre-shared-key", "psk")
            ?.let { node.put("pre-shared-key", it) }

        // Local addresses hide under many names, and ip/ipv6 are
        // often swapped in the wild: collect every candidate and
        // file each by its actual family.
        val addresses = mutableListOf<String>()
        for (key in listOf(
            "address", "local-address", "interface-address",
            "ipv4", "ip", "ipv6", "local-ip", "interface-ip",
        )) {
            query[key]?.let { value ->
                addresses.addAll(
                    value.split(',').map { it.trim() }
                        .filter { it.isNotEmpty() }
                )
            }
        }
        addresses.firstOrNull { !it.contains(':') }
            ?.let { node.put("ip", it) }
        addresses.firstOrNull { it.contains(':') }
            ?.let { node.put("ipv6", it) }

        q("mtu")?.toIntOrNull()?.let { node.put("mtu", it) }
        (q("persistent-keepalive", "keepalive", "persistentkeepalive"))
            ?.toIntOrNull()
            ?.let { node.put("persistent-keepalive", it) }
        q("allowed-ips", "allowedips", "allowed_ips")?.let { value ->
            val list = value.split(',').map { it.trim() }
                .filter { it.isNotEmpty() }
            if (list.isNotEmpty())
                node.put("allowed-ips", JSONArray(list))
        }
        q("dns")?.let { value ->
            val list = value.split(',').map { it.trim() }
                .filter { it.isNotEmpty() }
            if (list.isNotEmpty())
                node.put("dns", JSONArray(list))
        }
        q("reserved")?.let { value ->
            val numbers = value.split(',').mapNotNull {
                it.trim().toIntOrNull()
            }
            when {
                numbers.size == 3 ->
                    node.put("reserved", JSONArray(numbers))
                numbers.isEmpty() -> base64Decode(value)
                    ?.takeIf { it.size == 3 }
                    ?.let { bytes ->
                        node.put(
                            "reserved",
                            JSONArray(bytes.map { it.toInt() and 0xff })
                        )
                    }
            }
        }

        // AmneziaWG obfuscation parameters pass through into
        // amnezia-wg-option; numeric fields stay numeric, the
        // h/i/j header fields are strings in the kernel.
        val amnezia = JSONObject()
        for (key in listOf("jc", "jmin", "jmax", "s1", "s2", "s3", "s4")) {
            q(key)?.toIntOrNull()?.let { amnezia.put(key, it) }
        }
        for (key in listOf(
            "h1", "h2", "h3", "h4",
            "i1", "i2", "i3", "i4", "i5",
            "j1", "j2", "j3",
        )) {
            q(key)?.let { amnezia.put(key, it) }
        }
        q("itime")?.toLongOrNull()?.let { amnezia.put("itime", it) }
        q("version")?.toIntOrNull()?.let { amnezia.put("version", it) }
        val amneziaV3 = mapOf(
            "headerprotectionkey" to "header-protection-key",
            "header-protection-key" to "header-protection-key",
            "contentpaddingaddition" to "content-padding-addition",
            "content-padding-addition" to "content-padding-addition",
            "rekeyaftertime" to "rekey-after-time",
            "rekey-after-time" to "rekey-after-time",
            "rekeytimeout" to "rekey-timeout",
            "rekey-timeout" to "rekey-timeout",
            "rejectaftertime" to "reject-after-time",
            "reject-after-time" to "reject-after-time",
            "keepalivetimeout" to "keepalive-timeout",
            "keepalive-timeout" to "keepalive-timeout",
            "maxhandshakeattempts" to "max-handshake-attempts",
            "max-handshake-attempts" to "max-handshake-attempts",
        )
        for ((linkKey, field) in amneziaV3) {
            q(linkKey)?.let { amnezia.put(field, it) }
        }
        if (isTruthy(q("randomtrailers")) || isTruthy(q("random-trailers")))
            amnezia.put("random-trailers", true)
        if (isTruthy(q("disablecookies")) || isTruthy(q("disable-cookies")))
            amnezia.put("disable-cookies", true)
        if (amnezia.length() > 0)
            node.put("amnezia-wg-option", amnezia)

        return node
    }

    // ---- encoding helpers ----

    private fun isTruthy(value: String?): Boolean =
        value != null && (value == "1" || value.equals("true", true))

    private fun parseQuery(query: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty())
                continue
            val eq = pair.indexOf('=')
            if (eq >= 0) {
                result[percentDecode(pair.substring(0, eq))] =
                    percentDecode(pair.substring(eq + 1))
            } else {
                result[percentDecode(pair)] = ""
            }
        }
        return result
    }

    // Percent-decoding that keeps '+' literal: share links are
    // not form-encoded, and WireGuard keys contain raw '+'.
    private fun percentDecode(value: String): String {
        if (!value.contains('%'))
            return value
        val bytes = mutableListOf<Byte>()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '%' && i + 2 < value.length) {
                val hex = value.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    bytes.add(hex.toByte())
                    i += 3
                    continue
                }
            }
            for (b in c.toString().toByteArray(Charsets.UTF_8))
                bytes.add(b)
            i++
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    private val BASE64_VALUES = IntArray(128) { -1 }.apply {
        val alphabet =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        for ((index, c) in alphabet.withIndex())
            this[c.code] = index
        this['+'.code] = 62
        this['/'.code] = 63
        this['-'.code] = 62
        this['_'.code] = 63
    }

    // Accepts standard and URL-safe alphabets, missing padding
    // and embedded whitespace; null on anything else.
    fun base64Decode(value: String): ByteArray? {
        val clean = value.filter { !it.isWhitespace() }
            .trimEnd('=')
        if (clean.isEmpty() || clean.length % 4 == 1)
            return null

        val out = mutableListOf<Byte>()
        var buffer = 0
        var bits = 0
        for (c in clean) {
            if (c.code >= 128)
                return null
            val digit = BASE64_VALUES[c.code]
            if (digit < 0)
                return null
            buffer = (buffer shl 6) or digit
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.add((buffer shr bits).toByte())
            }
        }
        return out.toByteArray()
    }

    private fun base64DecodeToString(value: String): String? {
        val bytes = base64Decode(value) ?: return null
        val text = String(bytes, Charsets.UTF_8)
        // Reject binary garbage from inputs that merely happen
        // to be base64-shaped.
        if (text.any { it.code < 9 || it.code in 14..31 })
            return null
        return text
    }

    // ---- Clash YAML proxies segment ----

    // Returns null when the content is not YAML-shaped at all,
    // so the caller can try link/base64 extraction. A YAML
    // config with proxies yields them (dialer-proxy stripped:
    // it points into the source profile, not this one); one
    // with only proxy-providers yields the distinct error.
    private fun extractFromYaml(text: String): ExtractResult? {
        val lines = text.lines()
        var proxiesIndex = -1
        var hasProviders = false
        for ((index, line) in lines.withIndex()) {
            if (line.isEmpty() || line[0].isWhitespace() ||
                line.startsWith("#")
            ) {
                continue
            }
            when {
                line.startsWith("proxies:") -> proxiesIndex = index
                line.startsWith("proxy-providers:") -> hasProviders = true
            }
        }
        if (proxiesIndex < 0) {
            return if (hasProviders) {
                ExtractResult(
                    emptyList(),
                    "这个订阅只有 proxy-providers（远程节点集），" +
                        "没有能直接提取的节点；请改用纯节点订阅或分享链接"
                )
            } else {
                null
            }
        }

        val segment = collectYamlSegment(lines, proxiesIndex)
        val parsed = YamlMini.parse(segment) ?: return ExtractResult(
            emptyList(), "proxies 段解析失败，配置格式可能不受支持"
        )
        val list = parsed as? List<*> ?: return ExtractResult(
            emptyList(), "proxies 段不是节点列表"
        )

        val nodes = mutableListOf<JSONObject>()
        for (entry in list) {
            val map = entry as? Map<*, *> ?: continue
            val node = toJsonObject(map) ?: continue
            node.remove("dialer-proxy")
            if (node.optString("name").isNotEmpty() &&
                node.optString("type").isNotEmpty()
            ) {
                nodes.add(node)
            }
        }
        return if (nodes.isEmpty()) {
            ExtractResult(emptyList(), "proxies 段里没有可用节点")
        } else {
            ExtractResult(nodes)
        }
    }

    // The proxies: value: inline flow on the same line (possibly
    // wrapped until brackets balance) or the indented block
    // below it, up to the next top-level key.
    private fun collectYamlSegment(
        lines: List<String>,
        proxiesIndex: Int,
    ): String {
        val first = lines[proxiesIndex].substringAfter("proxies:").trim()
        if (first.isNotEmpty()) {
            val builder = StringBuilder(first)
            var index = proxiesIndex + 1
            while (!bracketsBalanced(builder.toString()) &&
                index < lines.size
            ) {
                builder.append('\n').append(lines[index])
                index++
            }
            return builder.toString()
        }

        val builder = StringBuilder()
        for (index in proxiesIndex + 1 until lines.size) {
            val line = lines[index]
            if (line.isNotBlank() && !line[0].isWhitespace() &&
                !line.startsWith("-")
            ) {
                break
            }
            builder.append(line).append('\n')
        }
        return builder.toString()
    }

    private fun bracketsBalanced(text: String): Boolean {
        var depth = 0
        var inSingle = false
        var inDouble = false
        for (c in text) {
            when (c) {
                '\'' -> if (!inDouble) inSingle = !inSingle
                '"' -> if (!inSingle) inDouble = !inDouble
                '[', '{' -> if (!inSingle && !inDouble) depth++
                ']', '}' -> if (!inSingle && !inDouble) depth--
            }
        }
        return depth <= 0
    }

    private fun toJsonObject(map: Map<*, *>): JSONObject? {
        val obj = JSONObject()
        for ((key, value) in map) {
            val name = key as? String ?: continue
            when (value) {
                null -> Unit
                is Map<*, *> -> toJsonObject(value)?.let { obj.put(name, it) }
                is List<*> -> obj.put(name, toJsonArray(value))
                else -> obj.put(name, value)
            }
        }
        return obj
    }

    private fun toJsonArray(list: List<*>): JSONArray {
        val array = JSONArray()
        for (value in list) {
            when (value) {
                null -> Unit
                is Map<*, *> -> toJsonObject(value)?.let { array.put(it) }
                is List<*> -> array.put(toJsonArray(value))
                else -> array.put(value)
            }
        }
        return array
    }

    // Minimal YAML reader for the proxies list shape: block
    // maps/lists by indentation, flow maps/lists, quoted and
    // plain scalars with int/bool/double typing. Anchors and
    // aliases are not resolved (an alias value is dropped by
    // the caller as a non-scalar), which covers the overwhelming
    // majority of subscription configs.
    private object YamlMini {
        private class Line(val indent: Int, val text: String)

        fun parse(segment: String): Any? {
            val trimmed = segment.trim()
            if (trimmed.isEmpty())
                return null
            if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
                return FlowParser(trimmed).parseValue()
            }

            val lines = segment.lines().mapNotNull { raw ->
                val line = raw.trimEnd()
                val text = line.trim()
                if (text.isEmpty() || text.startsWith("#"))
                    null
                else
                    Line(line.length - line.trimStart().length, text)
            }
            if (lines.isEmpty())
                return null

            val (value, _) = parseBlock(lines, 0, lines[0].indent)
            return value
        }

        // Parses the block starting at [start] whose entries sit
        // at [indent]; returns value and the next unconsumed line.
        private fun parseBlock(
            lines: List<Line>,
            start: Int,
            indent: Int,
        ): Pair<Any?, Int> {
            if (start >= lines.size)
                return null to start

            return if (isListItem(lines[start].text)) {
                parseList(lines, start, indent)
            } else {
                parseMap(lines, start, indent)
            }
        }

        private fun isListItem(text: String): Boolean =
            text == "-" || text.startsWith("- ")

        private fun parseList(
            lines: List<Line>,
            start: Int,
            indent: Int,
        ): Pair<Any?, Int> {
            val result = mutableListOf<Any?>()
            var index = start
            while (index < lines.size) {
                val line = lines[index]
                if (line.indent != indent || !isListItem(line.text))
                    break

                val rest = line.text.removePrefix("-").trim()
                when {
                    rest.isEmpty() -> {
                        // Nested block on the following lines.
                        if (index + 1 < lines.size &&
                            lines[index + 1].indent > indent
                        ) {
                            val (value, next) = parseBlock(
                                lines, index + 1, lines[index + 1].indent
                            )
                            result.add(value)
                            index = next
                        } else {
                            result.add(null)
                            index++
                        }
                    }
                    rest.startsWith("{") || rest.startsWith("[") -> {
                        result.add(FlowParser(rest).parseValue())
                        index++
                    }
                    findKeyColon(rest) >= 0 -> {
                        // Map whose first key shares the dash line;
                        // following keys sit at indent + 2 (the
                        // dash plus one space) in practice, but
                        // accept whatever deeper indent they use.
                        val mapIndent = if (index + 1 < lines.size &&
                            lines[index + 1].indent > indent &&
                            !isListItem(lines[index + 1].text)
                        ) {
                            lines[index + 1].indent
                        } else {
                            indent + 2
                        }
                        val synthetic = listOf(Line(mapIndent, rest)) +
                            lines.subList(index + 1, lines.size)
                        val (value, consumed) = parseMap(
                            synthetic, 0, mapIndent
                        )
                        result.add(value)
                        index += consumed
                    }
                    else -> {
                        result.add(parseScalar(rest))
                        index++
                    }
                }
            }
            return result to index
        }

        private fun parseMap(
            lines: List<Line>,
            start: Int,
            indent: Int,
        ): Pair<Any?, Int> {
            val result = linkedMapOf<String, Any?>()
            var index = start
            while (index < lines.size) {
                val line = lines[index]
                if (line.indent != indent || isListItem(line.text))
                    break

                val colon = findKeyColon(line.text)
                if (colon < 0)
                    break
                val key = unquote(line.text.substring(0, colon).trim())
                val valueText = line.text.substring(colon + 1).trim()

                when {
                    valueText.isEmpty() -> {
                        if (index + 1 < lines.size &&
                            lines[index + 1].indent > indent
                        ) {
                            val (value, next) = parseBlock(
                                lines, index + 1, lines[index + 1].indent
                            )
                            result[key] = value
                            index = next
                        } else if (index + 1 < lines.size &&
                            lines[index + 1].indent == indent &&
                            isListItem(lines[index + 1].text)
                        ) {
                            // YAML allows a list at the same indent
                            // as its key.
                            val (value, next) = parseList(
                                lines, index + 1, indent
                            )
                            result[key] = value
                            index = next
                        } else {
                            result[key] = null
                            index++
                        }
                    }
                    valueText.startsWith("{") ||
                        valueText.startsWith("[") -> {
                        result[key] = FlowParser(valueText).parseValue()
                        index++
                    }
                    else -> {
                        result[key] = parseScalar(valueText)
                        index++
                    }
                }
            }
            return result to index
        }

        // Colon separating key and value: first ": " or trailing
        // colon outside quotes, so URLs/IPv6 values survive.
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

        private fun parseScalar(raw: String): Any? {
            var value = raw.trim()
            if (!value.startsWith("\"") && !value.startsWith("'")) {
                val hash = value.indexOf(" #")
                if (hash >= 0)
                    value = value.substring(0, hash).trim()
            }
            if (value.startsWith("*"))
                return null // unresolved alias
            if (value.startsWith("&")) {
                // Anchor definition: keep the anchored value.
                val space = value.indexOf(' ')
                if (space < 0)
                    return null
                return parseScalar(value.substring(space + 1))
            }

            return when {
                value.length >= 2 && value.first() == '"' &&
                    value.last() == '"' -> unquoteDouble(value)
                value.length >= 2 && value.first() == '\'' &&
                    value.last() == '\'' ->
                    value.substring(1, value.lastIndex).replace("''", "'")
                value == "true" -> true
                value == "false" -> false
                value == "null" || value == "~" -> null
                else -> value.toIntOrNull()
                    ?: value.toLongOrNull()
                    ?: value.toDoubleOrNull()
                        ?.takeIf { value.any { c -> c == '.' || c == 'e' || c == 'E' } }
                    ?: value
            }
        }

        private fun unquote(value: String): String = when {
            value.length >= 2 && value.first() == '"' &&
                value.last() == '"' -> unquoteDouble(value)
            value.length >= 2 && value.first() == '\'' &&
                value.last() == '\'' ->
                value.substring(1, value.lastIndex).replace("''", "'")
            else -> value
        }

        private fun unquoteDouble(value: String): String {
            val body = value.substring(1, value.lastIndex)
            val builder = StringBuilder()
            var i = 0
            while (i < body.length) {
                val c = body[i]
                if (c == '\\' && i + 1 < body.length) {
                    when (val next = body[i + 1]) {
                        'n' -> builder.append('\n')
                        't' -> builder.append('\t')
                        'r' -> builder.append('\r')
                        'u' -> {
                            val hex = body.substring(
                                i + 2, minOf(i + 6, body.length)
                            )
                            hex.toIntOrNull(16)?.let {
                                builder.append(it.toChar())
                            }
                            i += 4
                        }
                        else -> builder.append(next)
                    }
                    i += 2
                } else {
                    builder.append(c)
                    i++
                }
            }
            return builder.toString()
        }

        // Flow style: {name: X, ws-opts: {path: /}, alpn: [h2]}
        private class FlowParser(private val text: String) {
            private var pos = 0

            fun parseValue(): Any? {
                skipSpaces()
                if (pos >= text.length)
                    return null
                return when (text[pos]) {
                    '{' -> parseFlowMap()
                    '[' -> parseFlowList()
                    '"', '\'' -> parseQuoted()
                    else -> parsePlain()
                }
            }

            private fun skipSpaces() {
                while (pos < text.length && text[pos].isWhitespace())
                    pos++
            }

            private fun parseFlowMap(): Map<String, Any?> {
                val result = linkedMapOf<String, Any?>()
                pos++ // {
                while (pos < text.length) {
                    skipSpaces()
                    if (pos < text.length && text[pos] == '}') {
                        pos++
                        break
                    }
                    val key = when {
                        pos < text.length &&
                            (text[pos] == '"' || text[pos] == '\'') ->
                            parseQuoted()
                        else -> parsePlain(stopAtColon = true)
                    }?.toString()?.trim() ?: break
                    skipSpaces()
                    if (pos < text.length && text[pos] == ':')
                        pos++
                    result[key] = parseValue()
                    skipSpaces()
                    if (pos < text.length && text[pos] == ',')
                        pos++
                }
                return result
            }

            private fun parseFlowList(): List<Any?> {
                val result = mutableListOf<Any?>()
                pos++ // [
                while (pos < text.length) {
                    skipSpaces()
                    if (pos < text.length && text[pos] == ']') {
                        pos++
                        break
                    }
                    result.add(parseValue())
                    skipSpaces()
                    if (pos < text.length && text[pos] == ',')
                        pos++
                }
                return result
            }

            private fun parseQuoted(): String {
                val quote = text[pos]
                val start = pos
                pos++
                while (pos < text.length) {
                    if (quote == '"' && text[pos] == '\\') {
                        pos += 2
                        continue
                    }
                    if (text[pos] == quote) {
                        pos++
                        break
                    }
                    pos++
                }
                return unquote(text.substring(start, pos))
            }

            private fun parsePlain(stopAtColon: Boolean = false): Any? {
                val start = pos
                var depth = 0
                while (pos < text.length) {
                    val c = text[pos]
                    when {
                        c == '{' || c == '[' -> depth++
                        c == '}' || c == ']' -> {
                            if (depth == 0)
                                return scalar(text.substring(start, pos))
                            depth--
                        }
                        c == ',' && depth == 0 ->
                            return scalar(text.substring(start, pos))
                        c == ':' && stopAtColon && depth == 0 &&
                            (pos + 1 >= text.length ||
                                text[pos + 1] == ' ' ||
                                text[pos + 1] == '{' ||
                                text[pos + 1] == '[') ->
                            return scalar(text.substring(start, pos))
                    }
                    pos++
                }
                return scalar(text.substring(start, pos))
            }

            private fun scalar(raw: String): Any? =
                parseScalar(raw.trim())
        }
    }
}
