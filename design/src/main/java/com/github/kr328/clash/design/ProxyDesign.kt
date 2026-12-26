package com.github.kr328.clash.design

import android.content.Context
import android.content.res.ColorStateList
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.viewpager2.widget.ViewPager2
import com.github.kr328.clash.core.model.Proxy
import com.github.kr328.clash.design.component.SpeedDisplay
import com.github.kr328.clash.design.store.ProxySortMode
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.design.adapter.ProxyAdapter
import com.github.kr328.clash.design.adapter.ProxyPageAdapter
import com.github.kr328.clash.design.component.ProxyMenu
import com.github.kr328.clash.design.component.ProxyViewConfig
import com.github.kr328.clash.design.databinding.DesignProxyBinding
import com.github.kr328.clash.design.model.ProxyState
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.resolveThemedColor
import com.github.kr328.clash.design.util.root
import com.google.android.material.tabs.TabLayoutMediator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ProxyDesign(
    context: Context,
    overrideMode: TunnelState.Mode?,
    groupNames: List<String>,
    uiStore: UiStore,
    // Currently active profile, so the delay test settings can show
    // and edit the auto test interval for this profile specifically.
    private val activeProfileUuid: String? = null,
    private val activeProfileName: String? = null,
) : Design<ProxyDesign.Request>(context) {
    sealed class Request {
        object ReloadAll : Request()
        object ReLaunch : Request()

        data class PatchMode(val mode: TunnelState.Mode?) : Request()
        data class Reload(val index: Int, val sort: ProxySortMode? = null) : Request()

        // Search box text changed; the activity filters the
        // currently displayed group by it (empty = no filter).
        data class SearchChanged(val query: String) : Request()

        // Long-pressed a group name tab: edit its manual top-pins.
        data class EditManualPinned(val index: Int) : Request()

        // Real speed test menu entries; they act on the currently
        // displayed group, which the activity resolves.
        object SpeedTestAll : Request()
        object SpeedTestMissing : Request()
        object SpeedTestSource : Request()
        object SpeedTestDuration : Request()
        object SpeedTestProgress : Request()

        data class CombinedSelect(val enabled: Boolean) : Request()
        data class Select(val index: Int, val name: String) : Request()
        data class UrlTest(val index: Int, val manual: Boolean = true) : Request()
        data class UrlTestProxy(val index: Int, val name: String) : Request()

        // Long-pressed a real proxy card: choose its chain front
        // group (dialer-proxy).
        data class SetDialerProxy(val name: String) : Request()

        // A group page became the displayed one (initial page is
        // reported by the activity after layout; this covers switches).
        data class PageShown(val index: Int) : Request()
    }

    private val binding = DesignProxyBinding
        .inflate(context.layoutInflater, context.root, false)

    private var config = ProxyViewConfig(context, uiStore.proxyLine)

    private val menu: ProxyMenu by lazy {
        ProxyMenu(
            context,
            binding.menuView,
            overrideMode,
            uiStore,
            requests,
            activeProfileUuid,
            activeProfileName
        ) {
            config.proxyLine = uiStore.proxyLine

            // ReloadAll alone does not change the column count of
            // pages already on screen (cached span indices, in-place
            // card updates); apply the new layout to them directly.
            (binding.pagesView.adapter as? ProxyPageAdapter)?.applyLayout()
        }
    }

    private val adapter: ProxyPageAdapter
        get() = binding.pagesView.adapter!! as ProxyPageAdapter

    private var horizontalScrolling = false

    // False until the pager has been positioned on the last-used
    // group. PageShown is only reported after that, so the initial
    // layout (which may briefly select page 0) does not auto-test
    // the wrong group; the activity reports the initial page itself.
    private var initialPagePositioned = false
    private val verticalBottomScrolled: Boolean
        get() = adapter.states[binding.pagesView.currentItem].bottom
    private var urlTesting: Boolean
        get() = adapter.states[binding.pagesView.currentItem].urlTesting
        set(value) {
            adapter.states[binding.pagesView.currentItem].urlTesting = value
        }

    override val root: View = binding.root

    // Proxies with a single-proxy delay test currently running; their
    // delay area shows an ellipsis until the result reload arrives.
    private val testingProxies = mutableSetOf<String>()

    suspend fun updateGroup(
        position: Int,
        proxies: List<Proxy>,
        selectable: Boolean,
        parent: ProxyState,
        links: Map<String, ProxyState>,
        fixed: String,
        keepUrlTesting: Boolean = false,
        speeds: Map<String, SpeedDisplay> = emptyMap(),
        topPinned: Set<String> = emptySet()
    ) {
        parent.fixed = fixed

        adapter.updateAdapter(
            position, proxies, selectable, parent, links, testingProxies,
            speeds, topPinned
        )

        // Progressive reloads during a delay test must not clear the
        // progress state; only the final reload after the test does.
        if (!keepUrlTesting)
            adapter.states[position].urlTesting = false

        updateUrlTestButtonStatus()
    }

    suspend fun requestRedrawVisible() {
        withContext(Dispatchers.Main) {
            adapter.requestRedrawVisible()
        }
    }

    suspend fun showModeSwitchTips() {
        withContext(Dispatchers.Main) {
            Toast.makeText(context, R.string.mode_switch_tips, Toast.LENGTH_LONG).show()
        }
    }

    init {
        binding.self = this

        binding.activityBarLayout.applyFrom(context)

        binding.menuView.setOnClickListener {
            menu.show()
        }

        if (groupNames.isEmpty()) {
            binding.emptyView.visibility = View.VISIBLE

            binding.urlTestView.visibility = View.GONE
            binding.tabLayoutView.visibility = View.GONE
            binding.elevationView.visibility = View.GONE
            binding.pagesView.visibility = View.GONE
            binding.urlTestFloatView.visibility = View.GONE
            binding.searchLayout.visibility = View.GONE
            binding.searchToggleView.visibility = View.GONE
        } else {
            binding.urlTestFloatView.supportImageTintList = ColorStateList.valueOf(
                context.resolveThemedColor(com.google.android.material.R.attr.colorOnPrimary)
            )

            binding.pagesView.apply {
                adapter = ProxyPageAdapter(
                    surface,
                    config,
                    List(groupNames.size) { index ->
                        ProxyAdapter(
                            config,
                            clicked = { name ->
                                requests.trySend(Request.Select(index, name))
                            },
                            delayClicked = { name ->
                                requests.trySend(Request.UrlTestProxy(index, name))
                            },
                            longClicked = { name ->
                                requests.trySend(Request.SetDialerProxy(name))
                            }
                        )
                    }
                ) {
                    if (it == currentItem)
                        updateUrlTestButtonStatus()
                }

                registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                    override fun onPageScrollStateChanged(state: Int) {
                        horizontalScrolling = state != ViewPager2.SCROLL_STATE_IDLE

                        updateUrlTestButtonStatus()
                    }

                    override fun onPageSelected(position: Int) {
                        uiStore.proxyLastGroup = groupNames[position]

                        // Refresh so delay results measured on another
                        // page (or by auto test) are not stale here.
                        requests.trySend(Request.Reload(position))

                        // Let the activity auto-test this group on
                        // enter/switch if that setting is enabled.
                        if (initialPagePositioned)
                            requests.trySend(Request.PageShown(position))
                    }
                })
            }

            TabLayoutMediator(binding.tabLayoutView, binding.pagesView) { tab, index ->
                tab.text = groupNames[index]
            }.attach()

            // Long-press a group name tab to edit that group's
            // manual top-pin list.
            for (index in groupNames.indices) {
                binding.tabLayoutView.getTabAt(index)?.view?.setOnLongClickListener {
                    requests.trySend(Request.EditManualPinned(index))

                    true
                }
            }

            // Node search: filters the displayed group only, after
            // hide/sort in the activity, so neither is disturbed.
            // Debounced so each keystroke does not re-query.
            var searchRunnable: Runnable? = null

            binding.searchView.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?, start: Int, count: Int, after: Int
                ) = Unit

                override fun onTextChanged(
                    s: CharSequence?, start: Int, before: Int, count: Int
                ) {
                    val query = s?.toString().orEmpty()

                    binding.searchClearView.visibility =
                        if (query.isEmpty()) View.GONE else View.VISIBLE

                    searchRunnable?.let { binding.searchView.removeCallbacks(it) }

                    val runnable = Runnable {
                        requests.trySend(Request.SearchChanged(query))
                    }
                    searchRunnable = runnable
                    binding.searchView.postDelayed(runnable, 300)
                }

                override fun afterTextChanged(s: Editable?) = Unit
            })

            binding.searchClearView.setOnClickListener {
                binding.searchView.setText("")
            }

            // Magnifier in the top bar (left of the lightning)
            // expands/collapses the search row below the tabs;
            // collapsing clears the query so the full group shows.
            binding.searchToggleView.setOnClickListener {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE)
                    as InputMethodManager

                val pageAdapter = binding.pagesView.adapter as? ProxyPageAdapter

                if (binding.searchLayout.visibility == View.VISIBLE) {
                    binding.searchView.setText("")
                    binding.searchLayout.visibility = View.GONE
                    pageAdapter?.setSearchBarVisible(false)
                    imm.hideSoftInputFromWindow(binding.searchView.windowToken, 0)
                } else {
                    binding.searchLayout.visibility = View.VISIBLE
                    pageAdapter?.setSearchBarVisible(true)
                    binding.searchView.requestFocus()
                    imm.showSoftInput(binding.searchView, InputMethodManager.SHOW_IMPLICIT)
                }
            }

            val initialPosition = groupNames.indexOf(uiStore.proxyLastGroup)

            binding.pagesView.post {
                if (initialPosition > 0)
                    binding.pagesView.setCurrentItem(initialPosition, false)

                initialPagePositioned = true
            }
        }
    }

    // No-arg overload for the data-binding onClick expressions in
    // design_proxy.xml, which cannot see Kotlin default arguments.
    fun requestUrlTesting() {
        requestUrlTesting(true)
    }

    val currentPageIndex: Int
        get() = binding.pagesView.currentItem

    fun requestUrlTesting(manual: Boolean) {
        requestUrlTestingAt(binding.pagesView.currentItem, manual)
    }

    // Start a group delay test for a specific page. Returns false if
    // that page is already testing (nothing was started).
    fun requestUrlTestingAt(index: Int, manual: Boolean): Boolean {
        if (binding.pagesView.adapter == null)
            return false

        if (index !in adapter.states.indices)
            return false

        if (adapter.states[index].urlTesting)
            return false

        adapter.states[index].urlTesting = true

        requests.trySend(Request.UrlTest(index, manual))

        updateUrlTestButtonStatus()

        return true
    }

    fun setProxyTesting(index: Int, name: String, testing: Boolean) {
        if (testing) {
            testingProxies.add(name)
        } else {
            testingProxies.remove(name)
        }

        adapter.setProxyTesting(index, name, testing)
    }

    fun isProxyTesting(name: String): Boolean {
        return name in testingProxies
    }

    // Show/hide the "speed test running" menu entry, which
    // reopens the progress dialog while a test runs in background.
    fun setSpeedTesting(running: Boolean) {
        menu.setSpeedTesting(running)
    }

    fun orderNames(index: Int): List<String> {
        if (binding.pagesView.adapter == null)
            return emptyList()

        return adapter.orderNames(index)
    }

    private fun updateUrlTestButtonStatus() {
        if (verticalBottomScrolled || horizontalScrolling || urlTesting) {
            binding.urlTestFloatView.hide()
        } else {
            binding.urlTestFloatView.show()
        }

        if (urlTesting) {
            binding.urlTestView.visibility = View.GONE
            binding.urlTestProgressView.visibility = View.VISIBLE
        } else {
            binding.urlTestView.visibility = View.VISIBLE
            binding.urlTestProgressView.visibility = View.GONE
        }
    }
}