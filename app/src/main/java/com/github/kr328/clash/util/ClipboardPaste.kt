package com.github.kr328.clash.util

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import androidx.appcompat.app.AlertDialog
import com.github.kr328.clash.design.store.UiStore
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

// Clipboard auto-paste for link inputs (new profile URL, extra
// node subscription URL). The first time either page is opened
// the user is asked once; the answer is stored in UiStore
// (ui.xml, so WebDAV backup carries it). Refusal means the
// clipboard is never read and the question never asked again.
// When allowed, the first URL in the clipboard is filled in on
// open -- never submitted automatically.
object ClipboardPaste {
    suspend fun maybeFill(
        activity: Activity,
        uiStore: UiStore,
        apply: (String) -> Unit,
    ) {
        when (uiStore.clipboardAutoPaste) {
            "deny" -> return
            "allow" -> readUrl(activity)?.let(apply)
            else -> {
                val allowed = ask(activity)
                uiStore.clipboardAutoPaste = if (allowed) "allow" else "deny"
                if (allowed)
                    readUrl(activity)?.let(apply)
            }
        }
    }

    private suspend fun ask(activity: Activity): Boolean =
        suspendCancellableCoroutine { continuation ->
            val dialog = AlertDialog.Builder(activity)
                .setTitle("自动粘贴剪贴板链接？")
                .setMessage(
                    "打开添加链接、添加节点订阅时，自动读取剪贴板里的" +
                        "链接填入输入框，不会自动提交。\n\n" +
                        "只问这一次；拒绝后永不再读剪贴板，也不再询问。"
                )
                .setPositiveButton("允许") { _, _ ->
                    if (continuation.isActive) continuation.resume(true)
                }
                .setNegativeButton("拒绝") { _, _ ->
                    if (continuation.isActive) continuation.resume(false)
                }
                .setOnDismissListener {
                    // Dismissing without choosing counts as refusal,
                    // so the question is only ever asked once.
                    if (continuation.isActive) continuation.resume(false)
                }
                .show()

            continuation.invokeOnCancellation { dialog.dismiss() }
        }

    private fun readUrl(activity: Activity): String? {
        val clipboard = activity.getSystemService(
            Context.CLIPBOARD_SERVICE
        ) as? ClipboardManager ?: return null

        val clip = try {
            clipboard.primaryClip
        } catch (e: Exception) {
            null
        } ?: return null

        if (clip.itemCount == 0)
            return null

        val text = try {
            clip.getItemAt(0).coerceToText(activity)?.toString()
        } catch (e: Exception) {
            null
        }

        return ExtraNodesLogic.extractUrl(text)
    }
}
