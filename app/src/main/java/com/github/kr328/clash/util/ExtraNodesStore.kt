package com.github.kr328.clash.util

import com.github.kr328.clash.core.model.ConfigurationOverride
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.TimeUnit

// Storage layer for extra nodes. The persist override keeps node
// objects as kotlinx JsonObject (core module model); the app
// module works with org.json JSONObject (ShareLinkParser output,
// edit forms). core declares kotlinx-serialization-json as
// `implementation`, which Gradle does not expose on the app
// compile classpath, so app/build.gradle.kts declares the same
// library itself and conversion goes through the JSON text form
// both sides already speak. Every protocol field round-trips
// untouched, including fields the edit form does not show.
object ExtraNodesStore {
    // One node source: id null = locally added nodes, otherwise
    // the subscription name.
    data class Source(
        val id: String?,
        val title: String,
        val url: String?,
        val nodes: List<JSONObject>,
    ) {
        fun keyOf(nodeName: String): String =
            if (id == null) ExtraNodesLogic.localKey(nodeName)
            else ExtraNodesLogic.subKey(id, nodeName)
    }

    fun JSONObject.toJsonObject(): JsonObject =
        Json.parseToJsonElement(toString()).jsonObject

    fun JsonObject.toJSONObject(): JSONObject = JSONObject(toString())

    fun nodeName(node: JSONObject): String = node.optString("name")

    fun nodeType(node: JSONObject): String = node.optString("type")

    fun sources(extra: ConfigurationOverride.ExtraNodes): List<Source> {
        val result = mutableListOf<Source>()

        result.add(
            Source(
                id = null,
                title = "本地节点",
                url = null,
                nodes = extra.local.map { it.toJSONObject() },
            )
        )

        for (sub in extra.subscriptions) {
            result.add(
                Source(
                    id = sub.name,
                    title = sub.name,
                    url = sub.url,
                    nodes = sub.nodes.map { it.toJSONObject() },
                )
            )
        }

        return result
    }

    data class AddResult(val added: Int, val renamed: Int)

    // Appends nodes to the local source, suffixing duplicate
    // names within the source. Existing nodes are never replaced.
    fun addLocal(
        extra: ConfigurationOverride.ExtraNodes,
        nodes: List<JSONObject>,
    ): AddResult {
        val existing = extra.local.map {
            it.toJSONObject().optString("name")
        }
        val deduped = ExtraNodesLogic.dedupeNames(
            existing,
            nodes.map { nodeName(it) },
        )

        val renamed = nodes.mapIndexed { index, node ->
            JSONObject(node.toString()).put("name", deduped.names[index])
        }

        extra.local = extra.local + renamed.map { it.toJsonObject() }

        return AddResult(renamed.size, deduped.renamed)
    }

    data class SubscriptionResult(
        val name: String,
        val refreshed: Boolean,
        val count: Int,
        val renamed: Int,
    )

    // Adds a pure-node subscription, or refreshes the existing
    // one when the URL is already stored (name kept, so include
    // keys stay valid; nodes that vanished are cleaned out of
    // include). A new subscription whose name is taken gets a
    // suffix. Node names are deduped within the subscription.
    fun upsertSubscription(
        extra: ConfigurationOverride.ExtraNodes,
        name: String?,
        url: String,
        nodes: List<JSONObject>,
    ): SubscriptionResult {
        val trimmedUrl = url.trim()
        val existing = extra.subscriptions.firstOrNull {
            it.url.trim() == trimmedUrl
        }

        val deduped = ExtraNodesLogic.dedupeNames(
            emptyList(),
            nodes.map { nodeName(it) },
        )
        val finalNodes = nodes.mapIndexed { index, node ->
            JSONObject(node.toString()).put("name", deduped.names[index])
        }

        if (existing != null) {
            val oldKeys = existing.nodes.map {
                ExtraNodesLogic.subKey(
                    existing.name,
                    it.toJSONObject().optString("name"),
                )
            }.toSet()
            val newKeys = deduped.names.map {
                ExtraNodesLogic.subKey(existing.name, it)
            }.toSet()

            existing.nodes = finalNodes.map { it.toJsonObject() }
            extra.include = ExtraNodesLogic.cleanRefreshedInclude(
                extra.include, oldKeys, newKeys,
            )

            return SubscriptionResult(
                existing.name, true, finalNodes.size, deduped.renamed,
            )
        }

        val wanted = name?.trim()?.takeIf { it.isNotEmpty() }
            ?: deriveSubscriptionName(trimmedUrl)
        val finalName = ExtraNodesLogic.uniqueName(
            wanted,
            extra.subscriptions.map { it.name }.toSet(),
        )

        extra.subscriptions = extra.subscriptions +
            ConfigurationOverride.ExtraSubscription(
                name = finalName,
                url = trimmedUrl,
                nodes = finalNodes.map { it.toJsonObject() },
            )

        return SubscriptionResult(
            finalName, false, finalNodes.size, deduped.renamed,
        )
    }

    fun deriveSubscriptionName(url: String): String {
        val host = try {
            URI(url).host
        } catch (e: Exception) {
            null
        }

        return host?.takeIf { it.isNotEmpty() } ?: "节点订阅"
    }

    // Deletes the named nodes from one source and cleans their
    // include references in every profile. Returns how many
    // nodes were actually removed.
    fun deleteNodes(
        extra: ConfigurationOverride.ExtraNodes,
        sourceId: String?,
        names: Set<String>,
    ): Int {
        if (names.isEmpty())
            return 0

        val removedKeys = names.map {
            if (sourceId == null) ExtraNodesLogic.localKey(it)
            else ExtraNodesLogic.subKey(sourceId, it)
        }.toSet()

        val removed = if (sourceId == null) {
            val before = extra.local.size
            extra.local = extra.local.filter {
                it.toJSONObject().optString("name") !in names
            }
            before - extra.local.size
        } else {
            val sub = extra.subscriptions.firstOrNull { it.name == sourceId }
                ?: return 0
            val before = sub.nodes.size
            sub.nodes = sub.nodes.filter {
                it.toJSONObject().optString("name") !in names
            }
            before - sub.nodes.size
        }

        if (removed > 0) {
            extra.include = ExtraNodesLogic.removeIncludeKeys(
                extra.include, removedKeys,
            )
        }

        return removed
    }

    // Deletes a whole source: all local nodes, or one
    // subscription. Include references to its nodes are cleaned.
    fun deleteSource(
        extra: ConfigurationOverride.ExtraNodes,
        sourceId: String?,
    ): Int {
        val names = if (sourceId == null) {
            extra.local.map { it.toJSONObject().optString("name") }
        } else {
            extra.subscriptions.firstOrNull { it.name == sourceId }
                ?.nodes?.map { it.toJSONObject().optString("name") }
                ?: return 0
        }

        val removed = deleteNodes(extra, sourceId, names.toSet())

        if (sourceId != null) {
            extra.subscriptions =
                extra.subscriptions.filter { it.name != sourceId }
        }

        return removed
    }

    // Replaces one node with its edited form. A rename that
    // clashes with another node in the same source is suffixed,
    // and include references follow the final name. Returns the
    // final node name.
    fun replaceNode(
        extra: ConfigurationOverride.ExtraNodes,
        sourceId: String?,
        oldName: String,
        newNode: JSONObject,
    ): String {
        val siblings = if (sourceId == null) {
            extra.local.map { it.toJSONObject().optString("name") }
        } else {
            extra.subscriptions.firstOrNull { it.name == sourceId }
                ?.nodes?.map { it.toJSONObject().optString("name") }
                ?: emptyList()
        }

        val finalName = ExtraNodesLogic.uniqueName(
            nodeName(newNode),
            siblings.filter { it != oldName }.toSet(),
        )
        val stored = JSONObject(newNode.toString())
            .put("name", finalName)
            .toJsonObject()

        if (sourceId == null) {
            extra.local = extra.local.map {
                if (it.toJSONObject().optString("name") == oldName) stored
                else it
            }
        } else {
            extra.subscriptions.firstOrNull { it.name == sourceId }?.let { sub ->
                sub.nodes = sub.nodes.map {
                    if (it.toJSONObject().optString("name") == oldName) stored
                    else it
                }
            }
        }

        val oldKey = if (sourceId == null) {
            ExtraNodesLogic.localKey(oldName)
        } else {
            ExtraNodesLogic.subKey(sourceId, oldName)
        }
        val newKey = if (sourceId == null) {
            ExtraNodesLogic.localKey(finalName)
        } else {
            ExtraNodesLogic.subKey(sourceId, finalName)
        }
        extra.include = ExtraNodesLogic.renameInclude(
            extra.include, oldKey, newKey,
        )

        return finalName
    }

    // Include keys are stored in the order given (source order,
    // then node order), which is also the injection order.
    fun setInclude(
        extra: ConfigurationOverride.ExtraNodes,
        profileUuid: String,
        keys: List<String>,
    ) {
        val include = extra.include.toMutableMap()
        if (keys.isEmpty()) {
            include.remove(profileUuid)
        } else {
            include[profileUuid] = keys.distinct()
        }
        extra.include = include
    }

    fun setPosition(
        extra: ConfigurationOverride.ExtraNodes,
        profileUuid: String,
        position: String,
    ) {
        val positions = extra.position.toMutableMap()
        if (position.isEmpty() || position == "last") {
            positions.remove(profileUuid)
        } else {
            positions[profileUuid] = position
        }
        extra.position = positions
    }

    class FetchException(message: String) : Exception(message)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    // Fetches a pure-node subscription and extracts plain nodes
    // from whatever shape it returns (share links, base64, or a
    // Clash config's proxies segment). This never goes through
    // the normal profile subscription path. Throws FetchException
    // with a Chinese message on any failure; the caller keeps
    // the previously stored nodes.
    fun fetchSubscriptionNodes(url: String): List<JSONObject> {
        val request = try {
            Request.Builder()
                .url(url.trim())
                // Many providers key the response shape off a
                // clash-like user agent; extractNodes handles
                // both the YAML and the base64/link forms.
                .header("User-Agent", "clash.meta")
                .build()
        } catch (e: Exception) {
            throw FetchException("链接格式不对，请检查后重试")
        }

        val body = try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw FetchException(
                        "服务器返回 HTTP ${response.code}，拉取失败"
                    )
                }

                val stream = response.body?.byteStream()
                    ?: throw FetchException("服务器没有返回内容")
                val buffer = ByteArray(64 * 1024)
                val output = java.io.ByteArrayOutputStream()
                var total = 0
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0)
                        break
                    total += read
                    if (total > MAX_SUBSCRIPTION_BYTES) {
                        throw FetchException("订阅内容太大（超过 10MB），已放弃")
                    }
                    output.write(buffer, 0, read)
                }
                String(output.toByteArray(), Charsets.UTF_8)
            }
        } catch (e: FetchException) {
            throw e
        } catch (e: Exception) {
            throw FetchException(
                "拉取失败：${e.message ?: e.javaClass.simpleName}"
            )
        }

        val extracted = ShareLinkParser.extractNodes(body)
        if (extracted.nodes.isEmpty()) {
            throw FetchException(
                extracted.error ?: "没有识别到节点"
            )
        }

        return extracted.nodes
    }

    private const val MAX_SUBSCRIPTION_BYTES = 10 * 1024 * 1024
}
