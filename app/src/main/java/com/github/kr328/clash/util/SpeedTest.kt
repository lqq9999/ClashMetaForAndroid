package com.github.kr328.clash.util

import com.github.kr328.clash.core.model.SpeedTestState
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

// Real download speed test sources, same set as the FlClash mod:
// Google by default because Cloudflare-fronted nodes cannot reach
// the CacheFly/Hetzner/Cloudflare files (TLS handshake fails)
// while Google and Firefox work. URLs are large public files; the
// test only downloads for the chosen window, never the whole file
// unless the node is fast enough to finish it.
enum class SpeedTestSource(
    val id: String,
    val label: String,
    val url: String,
    val note: String
) {
    Google(
        "google",
        "Google",
        "https://dl.google.com/chrome/install/GoogleChromeStandaloneEnterprise64.msi",
        "默认，CF 节点推荐"
    ),
    Firefox(
        "firefox",
        "Firefox",
        "https://download.mozilla.org/?product=firefox-latest-ssl&os=win64&lang=zh-CN",
        "CF 节点推荐"
    ),
    CacheFly(
        "cachefly",
        "CacheFly",
        "https://cachefly.cachefly.net/50mb.test",
        "CF 节点可能测不出"
    ),
    Hetzner(
        "hetzner",
        "Hetzner",
        "https://speed.hetzner.de/100MB.bin",
        "CF 节点可能测不出"
    ),
    Cloudflare(
        "cloudflare",
        "Cloudflare",
        "https://speed.cloudflare.com/__down?bytes=25000000",
        "CF 节点可能测不出"
    );

    // Source retried once after a failure: Google and Firefox back
    // each other up, every other source falls back to Google.
    fun fallback(): SpeedTestSource = when (this) {
        Google -> Firefox
        Firefox -> Google
        else -> Google
    }

    companion object {
        val DEFAULT = Google

        fun fromId(id: String?): SpeedTestSource =
            values().firstOrNull { it.id == id } ?: DEFAULT
    }
}

// Plain-language failure text for a finished test. Empty for a
// success. The raw kernel error stays in state.errorMessage for
// callers that want to show detail.
fun speedTestErrorText(state: SpeedTestState): String = when (state.errorCode) {
    "" -> ""
    "cancelled" -> "已取消"
    "busy" -> "已有测速在进行"
    "not_found" -> "节点不存在"
    "unsupported" -> "该节点不能测速"
    "invalid_url" -> "测速地址无效"
    "dns" -> "域名解析失败"
    "refused" -> "连接被拒绝"
    "timeout" -> "连接超时"
    "tls" -> "TLS 握手失败"
    "http" -> "服务器返回 HTTP ${state.httpStatus}"
    "reset" -> "连接被重置"
    "empty" -> "没有下载到数据"
    "dial" -> "连接失败"
    else -> "测速失败"
}

class SpeedTestOutcome(
    val state: SpeedTestState,
    val source: SpeedTestSource
)

// Runs one real speed test through the named leaf proxy, polling
// the kernel for progress. Cancelling the calling coroutine
// cancels the kernel download immediately and rethrows. When
// another test is already running the outcome carries the
// app-level error code "busy" instead of starting a second one.
suspend fun runSpeedTest(
    name: String,
    source: SpeedTestSource,
    durationSec: Int,
    onProgress: (SpeedTestState) -> Unit = {}
): SpeedTestOutcome {
    val started = withClash { startSpeedTest(name, source.url, durationSec) }

    if (!started) {
        return SpeedTestOutcome(
            SpeedTestState(done = true, name = name, url = source.url, errorCode = "busy"),
            source
        )
    }

    try {
        while (true) {
            val state = withClash { querySpeedTest() }

            onProgress(state)

            if (state.done)
                return SpeedTestOutcome(state, source)

            delay(250)
        }
    } catch (e: Throwable) {
        // Cancellation or a polling failure: never leave the
        // kernel download running orphaned behind us.
        withContext(NonCancellable) {
            runCatching { withClash { cancelSpeedTest() } }
        }

        throw e
    }
}

// One test with the automatic source fallback: a failure retries
// once on the fallback source. Cancellation and failures a
// different source cannot fix (busy, missing or unsupported node,
// bad URL) are returned as-is without retrying.
suspend fun runSpeedTestWithFallback(
    name: String,
    source: SpeedTestSource,
    durationSec: Int,
    onProgress: (SpeedTestState) -> Unit = {},
    onFallback: (from: SpeedTestSource, to: SpeedTestSource) -> Unit = { _, _ -> }
): SpeedTestOutcome {
    val first = runSpeedTest(name, source, durationSec, onProgress)

    if (first.state.succeeded)
        return first

    when (first.state.errorCode) {
        "cancelled", "busy", "not_found", "unsupported", "invalid_url" -> return first
    }

    val fallback = source.fallback()

    onFallback(source, fallback)

    return runSpeedTest(name, fallback, durationSec, onProgress)
}
