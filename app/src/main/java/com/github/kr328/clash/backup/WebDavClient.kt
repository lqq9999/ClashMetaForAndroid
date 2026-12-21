package com.github.kr328.clash.backup

import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

class WebDavException(message: String) : IOException(message)

class WebDavFile(val name: String, val lastModified: String)

/**
 * Minimal WebDAV client over OkHttp: Basic auth and the WebDAV
 * verbs MKCOL, PROPFIND, PUT, GET, DELETE.
 *
 * OkHttp is required because Android's HttpURLConnection rejects
 * MKCOL and PROPFIND in setRequestMethod, and writing its method
 * field by reflection is blocked by hidden-API restrictions on
 * real devices. OkHttp sends arbitrary methods natively.
 *
 * Works with Jianguoyun (dav.jianguoyun.com) app passwords.
 */
class WebDavClient(
    baseUrl: String,
    private val username: String,
    private val password: String,
    folder: String,
) {
    private val base = baseUrl.trim().trimEnd('/')
    private val folderSegments = folder.split('/').map { it.trim() }.filter { it.isNotEmpty() }

    val folderUrl: String
        get() = (listOf(base) + folderSegments.map { encodeSegment(it) }).joinToString("/")

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun encodeSegment(segment: String): String =
        URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    private fun request(url: String): Request.Builder {
        val builder = try {
            Request.Builder().url(url)
        } catch (e: IllegalArgumentException) {
            throw WebDavException("服务器地址不对：$url（${e.message}）")
        }
        return builder
            .header("Authorization", Credentials.basic(username, password, Charsets.UTF_8))
            .header("User-Agent", "CMFA-WebDAV-Backup")
    }

    private fun execute(request: Request): Response =
        client.newCall(request).execute()

    private fun errorFor(code: Int, action: String): WebDavException = WebDavException(
        when (code) {
            401, 403 -> "$action 失败：账号或应用密码不对（HTTP $code），坚果云要用第三方应用密码，不是登录密码"
            404 -> "$action 失败：远程路径不存在（HTTP 404），检查服务器地址和文件夹"
            409 -> "$action 失败：上级文件夹不存在（HTTP 409）"
            507 -> "$action 失败：云盘空间不足（HTTP 507）"
            else -> "$action 失败（HTTP $code）"
        }
    )

    /** Create the backup folder level by level; 405 = already there. */
    fun ensureFolder() {
        var current = base
        for (segment in folderSegments) {
            current = "$current/${encodeSegment(segment)}"
            execute(request(current).method("MKCOL", null).build()).use { response ->
                val code = response.code
                if (code != 201 && code != 405 && code != 301 && code != 200) {
                    throw errorFor(code, "创建远程文件夹")
                }
            }
        }
    }

    fun upload(file: File, remoteName: String) {
        val body = file.asRequestBody("application/zip".toMediaType())
        execute(request("$folderUrl/${encodeSegment(remoteName)}").put(body).build())
            .use { response ->
                if (response.code !in 200..299) throw errorFor(response.code, "上传备份")
            }
    }

    fun list(): List<WebDavFile> {
        val body = ("""<?xml version="1.0" encoding="utf-8"?>""" +
            """<propfind xmlns="DAV:"><prop><displayname/><getlastmodified/></prop></propfind>""")
            .toRequestBody("application/xml; charset=utf-8".toMediaType())
        val request = request("$folderUrl/")
            .header("Depth", "1")
            .method("PROPFIND", body)
            .build()
        return execute(request).use { response ->
            when {
                response.code == 404 -> emptyList()
                response.code !in 200..299 -> throw errorFor(response.code, "列远程备份")
                else -> parsePropfind(response.body?.string() ?: "")
            }
        }
    }

    private fun parsePropfind(text: String): List<WebDavFile> {
        // Tolerant parsing: Jianguoyun and others differ in namespace
        // prefixes (d:, D:, none), so match local names only.
        val files = mutableListOf<WebDavFile>()
        val responseRegex = Regex(
            "<(?:\\w+:)?response[\\s>].*?</(?:\\w+:)?response>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        val hrefRegex = Regex(
            "<(?:\\w+:)?href[^>]*>([^<]+)</(?:\\w+:)?href>",
            RegexOption.IGNORE_CASE
        )
        val modifiedRegex = Regex(
            "<(?:\\w+:)?getlastmodified[^>]*>([^<]*)</(?:\\w+:)?getlastmodified>",
            RegexOption.IGNORE_CASE
        )
        for (match in responseRegex.findAll(text)) {
            val block = match.value
            val href = hrefRegex.find(block)?.groupValues?.get(1)?.trim() ?: continue
            val name = try {
                URLDecoder.decode(href.trimEnd('/').substringAfterLast('/'), "UTF-8")
            } catch (e: Exception) {
                href.trimEnd('/').substringAfterLast('/')
            }
            if (name.isEmpty() || folderSegments.lastOrNull() == name) continue
            val modified = modifiedRegex.find(block)?.groupValues?.get(1)?.trim() ?: ""
            files.add(WebDavFile(name, modified))
        }
        return files
    }

    fun download(remoteName: String, target: File) {
        execute(request("$folderUrl/${encodeSegment(remoteName)}").get().build())
            .use { response ->
                if (response.code !in 200..299) throw errorFor(response.code, "下载备份")
                val body = response.body
                    ?: throw WebDavException("下载备份失败：服务器没有返回内容")
                target.parentFile?.mkdirs()
                body.byteStream().use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            }
    }

    fun delete(remoteName: String) {
        execute(request("$folderUrl/${encodeSegment(remoteName)}").delete().build())
            .use { response ->
                if (response.code !in 200..299 && response.code != 404) {
                    throw errorFor(response.code, "删除旧备份")
                }
            }
    }
}
