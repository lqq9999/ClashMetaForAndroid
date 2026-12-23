package com.github.kr328.clash.design.adapter

import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.design.component.ProxyView
import com.github.kr328.clash.design.component.ProxyViewConfig
import com.github.kr328.clash.design.component.ProxyViewState

class ProxyAdapter(
    private val config: ProxyViewConfig,
    private val clicked: (String) -> Unit,
    private val delayClicked: (String) -> Unit = {},
    private val longClicked: (String) -> Unit = {},
) : RecyclerView.Adapter<ProxyAdapter.Holder>() {
    class Holder(val view: ProxyView) : RecyclerView.ViewHolder(view)

    var selectable: Boolean = false
    var states: List<ProxyViewState> = emptyList()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        return Holder(ProxyView(config.context, config))
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val current = states[position]

        holder.view.apply {
            state = current

            setOnClickListener {
                // Tapping the delay area (right quarter of the card)
                // tests this single proxy; tapping anywhere else selects
                // it. The delay area also works in groups whose members
                // cannot be selected directly.
                if (lastTouchX >= width * 0.75f) {
                    delayClicked(current.proxy.name)
                } else if (selectable) {
                    clicked(current.proxy.name)
                }
            }

            // Long-press a real proxy card to set its chain front
            // group. Sub-groups and built-ins (DIRECT/REJECT/...)
            // have no dialer-proxy to set, so they do not consume
            // the long press.
            setOnLongClickListener {
                val proxy = current.proxy
                if (proxy.isGroup || proxy.type in BUILT_IN_TYPES) {
                    false
                } else {
                    longClicked(proxy.name)
                    true
                }
            }

            isFocusable = selectable
            isClickable = true
            isLongClickable = true

            current.update(true)
        }
    }

    override fun getItemCount(): Int {
        return states.size
    }

    companion object {
        private val BUILT_IN_TYPES = setOf(
            "Direct", "Reject", "RejectDrop", "Compatible",
            "Pass", "PassRule", "Rematch", "Dns",
        )
    }
}
