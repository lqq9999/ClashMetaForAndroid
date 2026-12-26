package com.github.kr328.clash.design

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.core.model.ConnectionInfo
import java.util.Locale

// Live connections page: search box, manual-rules entry, and a
// per-second refreshed list. Rows are keyed by connection id and
// diffed so the list does not flash while polling. Tapping a row
// asks to change its routing rule; the 断开 button closes it.
class ConnectionsDesign(context: Context) : Design<ConnectionsDesign.Request>(context) {
    sealed class Request {
        data class Click(val connection: ConnectionInfo) : Request()
        data class Disconnect(val connection: ConnectionInfo) : Request()
        object DisconnectAll : Request()
        object ManualRules : Request()
    }

    private val density = context.resources.displayMetrics.density

    private fun dp(value: Int): Int = (value * density).toInt()

    private val statusView = TextView(context).apply {
        textSize = 13f
        setPadding(dp(20), dp(4), dp(20), dp(4))
    }

    private val searchInput = EditText(context).apply {
        hint = "搜索域名 / 应用 / 规则 / 节点"
        setSingleLine(true)
    }

    private val adapter = ConnectionAdapter(context) { request ->
        requests.trySend(request)
    }

    private var all: List<ConnectionInfo> = emptyList()
    private var query: String = ""

    override val root: View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(76), 0, 0)

        addView(TextView(context).apply {
            text = "实时请求"
            textSize = 22f
            setPadding(dp(20), 0, dp(20), dp(8))
        })

        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), 0, dp(12), 0)

            addView(searchInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(Button(context).apply {
                text = "断开全部"
                setOnClickListener { requests.trySend(Request.DisconnectAll) }
            })
            addView(Button(context).apply {
                text = "手动规则"
                setOnClickListener { requests.trySend(Request.ManualRules) }
            })
        })

        addView(statusView)

        addView(RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = this@ConnectionsDesign.adapter
            itemAnimator = null
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))
    }

    init {
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim()?.lowercase(Locale.ROOT) ?: ""
                applyFilter()
            }
        })
    }

    fun setStatus(text: String) {
        statusView.text = text
    }

    fun submit(connections: List<ConnectionInfo>) {
        all = connections
        applyFilter()
    }

    private fun applyFilter() {
        val filtered = if (query.isEmpty()) {
            all
        } else {
            all.filter { c ->
                c.host.lowercase(Locale.ROOT).contains(query) ||
                    c.destinationIP.contains(query) ||
                    c.appLabel.lowercase(Locale.ROOT).contains(query) ||
                    c.appPackage.lowercase(Locale.ROOT).contains(query) ||
                    c.rule.lowercase(Locale.ROOT).contains(query) ||
                    c.rulePayload.lowercase(Locale.ROOT).contains(query) ||
                    c.chains.any { it.lowercase(Locale.ROOT).contains(query) }
            }
        }

        adapter.submitList(filtered)
    }

    private class ConnectionAdapter(
        private val context: Context,
        private val onRequest: (Request) -> Unit,
    ) : ListAdapter<ConnectionInfo, ConnectionAdapter.Holder>(Diff) {

        private val iconCache = HashMap<String, Drawable?>()

        class Holder(val root: LinearLayout) : RecyclerView.ViewHolder(root) {
            val icon: ImageView = root.getChildAt(0) as ImageView
            val texts: LinearLayout = root.getChildAt(1) as LinearLayout
            val title: TextView = texts.getChildAt(0) as TextView
            val app: TextView = texts.getChildAt(1) as TextView
            val detail: TextView = texts.getChildAt(2) as TextView
            val disconnect: Button = root.getChildAt(2) as Button
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val density = context.resources.displayMetrics.density
            fun dp(value: Int) = (value * density).toInt()

            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(8), dp(8), dp(8))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            row.addView(ImageView(context), LinearLayout.LayoutParams(dp(40), dp(40)))

            row.addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(8), 0)
                addView(TextView(context).apply {
                    textSize = 15f
                    typeface = Typeface.DEFAULT_BOLD
                    setSingleLine(true)
                })
                addView(TextView(context).apply {
                    textSize = 13f
                    setSingleLine(true)
                })
                addView(TextView(context).apply {
                    textSize = 12f
                })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            row.addView(Button(context).apply {
                text = "断开"
                textSize = 12f
            })

            return Holder(row)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val c = getItem(position)

            holder.icon.setImageDrawable(iconFor(c.appPackage))

            val target = when {
                c.host.isNotEmpty() -> "${c.host}:${c.destinationPort}"
                c.destinationIP.contains(":") -> "[${c.destinationIP}]:${c.destinationPort}"
                else -> "${c.destinationIP}:${c.destinationPort}"
            }
            holder.title.text = target
            holder.app.text = c.appLabel.ifEmpty { "未知应用" }

            val rule = if (c.rulePayload.isEmpty()) c.rule else "${c.rule},${c.rulePayload}"
            val chain = c.chains.joinToString(" → ")
            val seconds = if (c.start > 0) {
                ((System.currentTimeMillis() - c.start) / 1000).coerceAtLeast(0)
            } else {
                0
            }
            holder.detail.text = buildString {
                append(c.network.uppercase(Locale.ROOT))
                if (rule.isNotEmpty()) append(" · ").append(rule)
                if (chain.isNotEmpty()) append("\n").append(chain)
                append("\n↑").append(formatBytes(c.upload))
                append(" ↓").append(formatBytes(c.download))
                append(" · ").append(formatDuration(seconds))
            }

            holder.root.setOnClickListener { onRequest(Request.Click(c)) }
            holder.disconnect.setOnClickListener { onRequest(Request.Disconnect(c)) }
        }

        private fun iconFor(packageName: String): Drawable? {
            if (packageName.isEmpty())
                return context.packageManager.defaultActivityIcon

            return iconCache.getOrPut(packageName) {
                runCatching {
                    context.packageManager.getApplicationIcon(packageName)
                }.getOrNull()
            } ?: context.packageManager.defaultActivityIcon
        }

        private fun formatBytes(bytes: Long): String {
            return when {
                bytes < 1024 -> "$bytes B"
                bytes < 1024 * 1024 -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
                bytes < 1024L * 1024 * 1024 ->
                    String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0)
                else -> String.format(Locale.ROOT, "%.2f GB", bytes / 1024.0 / 1024.0 / 1024.0)
            }
        }

        private fun formatDuration(seconds: Long): String {
            return when {
                seconds < 60 -> "${seconds}秒"
                seconds < 3600 -> "${seconds / 60}分${seconds % 60}秒"
                else -> "${seconds / 3600}时${seconds % 3600 / 60}分"
            }
        }

        companion object Diff : DiffUtil.ItemCallback<ConnectionInfo>() {
            override fun areItemsTheSame(oldItem: ConnectionInfo, newItem: ConnectionInfo): Boolean {
                return oldItem.id == newItem.id
            }

            override fun areContentsTheSame(oldItem: ConnectionInfo, newItem: ConnectionInfo): Boolean {
                return oldItem == newItem
            }
        }
    }
}
