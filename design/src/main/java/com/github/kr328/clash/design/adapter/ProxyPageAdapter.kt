package com.github.kr328.clash.design.adapter

import android.view.ViewGroup
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.core.model.Proxy
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.component.ProxyPageFactory
import com.github.kr328.clash.design.component.ProxyViewConfig
import com.github.kr328.clash.design.component.ProxyViewState
import com.github.kr328.clash.design.component.SpeedDisplay
import com.github.kr328.clash.design.model.ProxyPageState
import com.github.kr328.clash.design.model.ProxyState
import com.github.kr328.clash.design.ui.Surface
import com.github.kr328.clash.design.util.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

class ProxyPageAdapter(
    private val surface: Surface,
    private val config: ProxyViewConfig,
    private val adapters: List<ProxyAdapter>,
    private val stateChanged: (Int) -> Unit,
) : RecyclerView.Adapter<ProxyPageFactory.Holder>() {
    private val factory = ProxyPageFactory(config)
    private var parent: RecyclerView? = null

    // Page RecyclerViews currently bound by the pager, so a layout
    // (column count) change can be applied to them immediately.
    // Weak references plus removal on recycle: ViewPager2 recycles
    // page holders, and a recycled page must not be kept alive here.
    private val boundPages = mutableSetOf<WeakReference<RecyclerView>>()

    // The search row only reserves list top padding while it is
    // expanded via the magnifier; collapsed it takes no height.
    private var searchBarVisible = false

    private fun headerTop(): Int {
        val context = config.context
        var top = context.getPixels(R.dimen.toolbar_height) +
            context.getPixels(R.dimen.tab_layout_height)

        if (searchBarVisible)
            top += context.getPixels(R.dimen.proxy_search_bar_height)

        return top
    }

    fun setSearchBarVisible(visible: Boolean) {
        if (searchBarVisible == visible)
            return

        searchBarVisible = visible

        boundPages.removeAll { it.get() == null }
        boundPages.mapNotNull { it.get() }.forEach { recyclerView ->
            recyclerView.setPaddingRelative(
                0,
                surface.insets.top + headerTop(),
                0,
                surface.insets.bottom
            )
            recyclerView.requestLayout()
        }
    }

    val states = List(adapters.size) { ProxyPageState() }

    suspend fun updateAdapter(
        position: Int,
        proxies: List<Proxy>,
        selectable: Boolean,
        parent: ProxyState,
        links: Map<String, ProxyState>,
        testingProxies: Set<String> = emptySet(),
        speeds: Map<String, SpeedDisplay> = emptyMap(),
        topPinnedNames: Set<String> = emptySet()
    ) {
        // Fast path: same proxies in the same order (the common case
        // for the 500ms progressive refreshes during a delay test,
        // where only delay values change). Update the existing view
        // states in place and just redraw the visible cards.
        // Notifying a whole-range change here rebinds every card and,
        // with the default item animator, cross-fades the whole list
        // twice a second -- the flashing seen while testing.
        val updatedInPlace = withContext(Dispatchers.Main) {
            val adapter = adapters[position]
            val old = adapter.states

            if (old.size == proxies.size &&
                old.indices.all { old[it].proxy.name == proxies[it].name }
            ) {
                adapter.selectable = selectable

                old.forEachIndexed { index, state ->
                    state.proxy = proxies[index]
                    state.testing = proxies[index].name in testingProxies
                    state.speed = speeds[proxies[index].name] ?: SpeedDisplay()
                    state.topPinned = proxies[index].name in topPinnedNames
                }

                requestRedrawVisible()

                true
            } else {
                false
            }
        }

        if (updatedInPlace)
            return

        val newStates = withContext(Dispatchers.Default) {
            proxies.map {
                val link = if (it.isGroup) links[it.name] else null

                ProxyViewState(config, it, parent, link, it.name in testingProxies).apply {
                    speed = speeds[it.name] ?: SpeedDisplay()
                    topPinned = it.name in topPinnedNames
                }
            }
        }

        withContext(Dispatchers.Main) {
            adapters[position].apply {
                this.selectable = selectable
                this.states = newStates

                // The roster changed (hide-timeout toggled, sorting
                // reordered, a node dropped out mid-test, ...).
                // swapDataSet's whole-range remove/insert left the
                // page already on screen showing the old cards
                // until the proxy page was re-entered -- the same
                // class of bug as the layout switch not applying
                // (see applyLayout). A full data-set change plus
                // a forced relayout of the bound page applies the
                // new roster immediately. This path is not the
                // 500ms test polling fast path above, and the item
                // animator is off, so it does not reintroduce the
                // flashing while testing.
                notifyDataSetChanged()
            }

            boundPages.removeAll { it.get() == null }

            boundPages.mapNotNull { it.get() }
                .filter { it.position == position }
                .forEach { recyclerView ->
                    (recyclerView.layoutManager as? GridLayoutManager)
                        ?.spanSizeLookup?.invalidateSpanIndexCache()

                    recyclerView.requestLayout()
                }

            requestRedrawVisible()
        }
    }

    // Displayed proxy names of one page, in order. Used to freeze
    // the order while a delay test runs.
    fun orderNames(position: Int): List<String> =
        adapters.getOrNull(position)?.states?.map { it.proxy.name }
            ?: emptyList()

    fun setProxyTesting(position: Int, name: String, testing: Boolean) {
        adapters[position].states.forEach {
            if (it.proxy.name == name)
                it.testing = testing
        }

        requestRedrawVisible()
    }

    fun requestRedrawVisible() {
        factory.fromRoot(parent?.firstVisibleView ?: return)
            .recyclerView.invalidateChildren()
    }

    // Apply a column-count (proxyLine) change to every page the
    // pager has already created, so switching layout takes effect
    // immediately instead of after leaving and re-entering the
    // proxy page. The span size lookup reads config.proxyLine
    // dynamically, but GridLayoutManager caches span indices, and
    // the in-place update fast path in updateAdapter neither
    // rebinds nor re-measures cards -- so without this the current
    // page keeps the old column count. Pages not yet created read
    // the new config when they are. Layout switching is rare, so a
    // full rebind here does not affect the anti-flash fast path
    // used while a delay test is running.
    fun applyLayout() {
        boundPages.removeAll { it.get() == null }

        // Snapshot first: notifying may recycle pages, which
        // mutates boundPages from onViewRecycled.
        boundPages.mapNotNull { it.get() }.forEach { recyclerView ->

            (recyclerView.layoutManager as? GridLayoutManager)
                ?.spanSizeLookup?.invalidateSpanIndexCache()

            recyclerView.adapter?.notifyDataSetChanged()
            recyclerView.requestLayout()
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ProxyPageFactory.Holder {
        val holder = factory.newInstance()

        holder.recyclerView.bindInsets(surface, top = { headerTop() })
        holder.recyclerView.addScrolledToBottomObserver { view, bottom ->
            val position = view.position
            val state = states[position]

            if (state.bottom != bottom) {
                state.bottom = bottom

                stateChanged(position)
            }
        }

        return holder
    }

    override fun onBindViewHolder(holder: ProxyPageFactory.Holder, position: Int) {
        val adapter = adapters[position]

        states[position].bottom = false

        holder.recyclerView.apply {
            this.position = position
            this.swapAdapter(adapter, false)

            // A recycled page holder may still hold span indices
            // cached under the previous column count.
            (layoutManager as? GridLayoutManager)
                ?.spanSizeLookup?.invalidateSpanIndexCache()
        }

        boundPages.removeAll { it.get() == null || it.get() == holder.recyclerView }
        boundPages.add(WeakReference(holder.recyclerView))
    }

    override fun onViewRecycled(holder: ProxyPageFactory.Holder) {
        boundPages.removeAll { it.get() == null || it.get() == holder.recyclerView }

        super.onViewRecycled(holder)
    }

    override fun getItemCount(): Int {
        return adapters.size
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        this.parent = recyclerView

        recyclerView.isFocusable = false
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        this.parent = null
    }


    private var RecyclerView.position: Int
        get() {
            return tag as? Int ?: -1
        }
        set(value) {
            tag = value
        }
}