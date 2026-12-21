package com.github.kr328.clash.design.store

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import com.github.kr328.clash.common.store.Store
import com.github.kr328.clash.common.store.asStoreProvider
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.design.model.AppInfoSort
import com.github.kr328.clash.design.model.DarkMode

class UiStore(context: Context) {
    private val store = Store(
        context
            .getSharedPreferences(PREFERENCE_NAME, Context.MODE_PRIVATE)
            .asStoreProvider()
    )

    var enableVpn: Boolean by store.boolean(
        key = "enable_vpn",
        defaultValue = true
    )

    var darkMode: DarkMode by store.enum(
        key = "dark_mode",
        defaultValue = DarkMode.Auto,
        values = DarkMode.values()
    )

    var hideAppIcon: Boolean by store.boolean(
        key = "hide_app_icon",
        defaultValue = context.packageManager.getComponentEnabledSetting(context.mainActivityAlias)
            .let { state ->
                state != PackageManager.COMPONENT_ENABLED_STATE_ENABLED &&
                        state != PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            },
    )

    var hideFromRecents: Boolean by store.boolean(
        key = "hide_from_recents",
        defaultValue = false,
    )

    var proxyExcludeNotSelectable by store.boolean(
        key = "proxy_exclude_not_selectable",
        defaultValue = false,
    )

    var proxyLine: Int by store.int(
        key = "proxy_line",
        defaultValue = 2
    )

    var proxySort: ProxySort by store.enum(
        key = "proxy_sort",
        defaultValue = ProxySort.Default,
        values = ProxySort.values()
    )

    var proxyLastGroup: String by store.string(
        key = "proxy_last_group",
        defaultValue = ""
    )

    // Delay test settings. An empty test URL means: use the URL/timeout
    // from the profile itself (legacy provider health check).
    var proxyTestUrl: String by store.string(
        key = "proxy_test_url",
        defaultValue = "https://www.gstatic.com/generate_204"
    )

    var proxyTestTimeoutSec: Int by store.int(
        key = "proxy_test_timeout_sec",
        defaultValue = 5
    )

    // 0 = off, otherwise seconds between automatic delay tests of the
    // currently displayed group while the proxy page is in foreground.
    var proxyAutoTestIntervalSec: Int by store.int(
        key = "proxy_auto_test_interval_sec",
        defaultValue = 0
    )

    // Hide proxies that were tested and timed out, including the
    // currently used / pinned one (sub-groups are never hidden).
    var proxyHideTimeout: Boolean by store.boolean(
        key = "proxy_hide_timeout",
        defaultValue = false
    )

    // Automatically delay-test the displayed group when entering the
    // proxy page or switching to another group page.
    var proxyAutoTestOnEnter: Boolean by store.boolean(
        key = "proxy_auto_test_on_enter",
        defaultValue = true
    )

    // After a manual group delay test, sort the list by delay.
    var proxyAutoSortByDelay: Boolean by store.boolean(
        key = "proxy_auto_sort_by_delay",
        defaultValue = true
    )

    var accessControlSort: AppInfoSort by store.enum(
        key = "access_control_sort",
        defaultValue = AppInfoSort.Label,
        values = AppInfoSort.values(),
    )

    var accessControlReverse: Boolean by store.boolean(
        key = "access_control_reverse",
        defaultValue = false
    )

    var accessControlSystemApp: Boolean by store.boolean(
        key = "access_control_system_app",
        defaultValue = false,
    )

    companion object {
        private const val PREFERENCE_NAME = "ui"

        val Context.mainActivityAlias: ComponentName
            get() = ComponentName(this, "com.github.kr328.clash.MainActivityAlias")
    }
}