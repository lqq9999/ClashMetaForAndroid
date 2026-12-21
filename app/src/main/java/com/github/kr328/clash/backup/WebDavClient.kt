package com.github.kr328.clash.backup

import android.util.Base64
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder

class WebDavException(message: String) : IOException(message)

class WebDavFile(val name: String, val lastModified: String)

/**
 * Minimal WebDAV client over HttpURLConnection (no extra
 * dependencies): Basic auth, MKCOL/PUT/PROPFIND/GET/DELETE.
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

    private fun encodeSegment(segment: String): String =
        URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    /**
     * Android's HttpURLConnection.setRequestMethod only accepts the
     * fixed JDK list (GET/POST/HEAD/OPTIONS/PUT/DELETE/TRACE) and
     * throws ProtocolException("Invalid HTTP method: MKCOL") for
     * WebDAV verbs. The underlying implementation just sends the
     * protected `method` field, so set it by reflection as a
     * fallback (the field is part of the documented SDK surface).
     */
    private fun setMethod(connection: HttpURLConnection, method: String) {
        try {
            connection.requestMethod = method
            return
        } catch (e: ProtocolException) {
            // Fall through to reflection for MKCOL/PROPFIND.
        }
        try {
            val field = HttpURLConnection::class.java.getDeclaredField("method")
            field.isAccessible = true
            field.set(connection, method)
        } catch (e: Exception) {
            throw WebDavException(
                "此系统不支持 WebDAV 方法 $method（${e.javaClass.simpleName}: ${e.message}）"
            )
        }
        if (connection.requestMethod != method) {
            throw WebDavException("此系统不支持 WebDAV 方法 $method")
        }
    }

    private fun open(url: String, method: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        setMethod(connection, method)
        connection.connectTimeout = 15_000
        connection.readTimeout = 60_000
        connection.instanceFollowRedirects = true
        val credentials = Base64.encodeToString(
            "$username:$password".toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP
        )
        connection.setRequestProperty("Authorization", "Basic $credentials")
        connection.setRequestProperty("User-Agent", "CMFA-WebDAV-Backup")
        return connection
    }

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
            val connection = open(current, "MKCOL")
            try {
                val code = connection.responseCode
                if (code != 201 && code != 405 && code != 301 && code != 200) {
                    throw errorFor(code, "创建远程文件夹")
                }
            } finally {
                connection.disconnect()
            }
        }
    }

    fun upload(file: File, remoteName: String) {
        val connection = open("$folderUrl/${encodeSegment(remoteName)}", "PUT")
        try {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/zip")
            connection.setFixedLengthStreamingMode(file.length())
            file.inputStream().use { input ->
                connection.outputStream.use { output -> input.copyTo(output) }
            }
            val code = connection.responseCode
            if (code !in 200..299) throw errorFor(code, "上传备份")
        } finally {
            connection.disconnect()
        }
    }

    fun list(): List<WebDavFile> {
        val connection = open("$folderUrl/", "PROPFIND")
        try {
            connection.doOutput = true
            connection.setRequestProperty("Depth", "1")
            connection.setRequestProperty("Content-Type", "application/xml; charset=utf-8")
            val body = """<?xml version="1.0" encoding="utf-8"?>""" +
                """<propfind xmlns="DAV:"><prop><displayname/><getlastmodified/></prop></propfind>"""
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code == 404) return emptyList()
            if (code !in 200..299) throw errorFor(code, "列远程备份")
            val text = connection.inputStream.bufferedReader(Charsets.UTF_8).readText()
            return parsePropfind(text)
        } finally {
            connection.disconnect()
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
        val connection = open("$folderUrl/${encodeSegment(remoteName)}", "GET")
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw errorFor(code, "下载备份")
            target.parentFile?.mkdirs()
            connection.inputStream.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        } finally {
            connection.disconnect()
        }
    }

    fun delete(remoteName: String) {
        val connection = open("$folderUrl/${encodeSegment(remoteName)}", "DELETE")
        try {
            val code = connection.responseCode
            if (code !in 200..299 && code != 404) throw errorFor(code, "删除旧备份")
        } finally {
            connection.disconnect()
        }
    }
}
