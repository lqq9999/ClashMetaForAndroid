package com.github.kr328.clash.design.store

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import com.github.kr328.clash.common.store.Store
import com.github.kr328.clash.common.store.asStoreProvider
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.design.model.AppInfoSort
import com.github.kr328.clash.design.model.DarkMode
import java.net.URLDecoder
import java.net.URLEncoder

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

    // Six-way sort mode (v21), global for all groups. Stored by
    // enum name; empty means not set yet, in which case the legacy
    // proxySort choice migrates (Default/Delay/Title -> Default/
    // Delay/Name) so upgrading keeps the user's existing sort.
    private var proxySortModeRaw: String by store.string(
        key = "proxy_sort_mode",
        defaultValue = ""
    )

    var proxySortMode: ProxySortMode
        get() = ProxySortMode.fromName(proxySortModeRaw)
            ?: ProxySortMode.fromLegacy(proxySort.name)
            ?: ProxySortMode.Default
        set(value) {
            proxySortModeRaw = value.name

            // Keep the legacy value in step for the modes it can
            // express; the kernel is always asked for configured
            // order now and sorting happens locally.
            proxySort = when (value) {
                ProxySortMode.Default -> ProxySort.Default
                ProxySortMode.Delay -> ProxySort.Delay
                ProxySortMode.Name -> ProxySort.Title
                else -> proxySort
            }
        }

    // Combined auto-selection: after a delay or speed test, switch
    // (selector) or pin (url-test/fallback) the combined-best node
    // when it is clearly better, at most once per group per
    // 10 minutes. Default off.
    var proxyCombinedSelect: Boolean by store.boolean(
        key = "proxy_combined_select",
        defaultValue = false
    )

    // Manual top-pin lists per profile + group (see
    // ManualPinFormat). In ui.xml, so WebDAV backup carries them.
    private var proxyManualPinned: String by store.string(
        key = "proxy_manual_pinned",
        defaultValue = ""
    )

    fun manualPinnedFor(profileUuid: String?, group: String): List<String> {
        if (profileUuid.isNullOrEmpty())
            return emptyList()

        return ManualPinFormat.parse(proxyManualPinned)[
            ManualPinFormat.key(profileUuid, group)
        ] ?: emptyList()
    }

    fun setManualPinnedFor(
        profileUuid: String?,
        group: String,
        names: List<String>
    ) {
        if (profileUuid.isNullOrEmpty())
            return

        val entries = ManualPinFormat.parse(proxyManualPinned).toMutableMap()
        val key = ManualPinFormat.key(profileUuid, group)

        if (names.isEmpty()) {
            entries.remove(key)
        } else {
            entries[key] = names.distinct()
        }

        proxyManualPinned = ManualPinFormat.serialize(entries)
    }

    // Combined-selection bookkeeping per profile + group (see
    // AutoPinFormat): which node it auto-pinned and when it last
    // switched, for manual-pin protection and the cooldown.
    private var proxyAutoPinned: String by store.string(
        key = "proxy_auto_pinned",
        defaultValue = ""
    )

    fun autoPinFor(profileUuid: String?, group: String): AutoPinFormat.Entry? {
        if (profileUuid.isNullOrEmpty())
            return null

        return AutoPinFormat.parse(proxyAutoPinned)[
            AutoPinFormat.key(profileUuid, group)
        ]
    }

    fun setAutoPinFor(
        profileUuid: String?,
        group: String,
        node: String,
        lastSwitchAt: Long
    ) {
        if (profileUuid.isNullOrEmpty())
            return

        val entries = AutoPinFormat.parse(proxyAutoPinned).toMutableMap()

        entries[AutoPinFormat.key(profileUuid, group)] =
            AutoPinFormat.Entry(node, lastSwitchAt)

        proxyAutoPinned = AutoPinFormat.serialize(entries)
    }

    fun clearAutoPinFor(profileUuid: String?, group: String) {
        if (profileUuid.isNullOrEmpty())
            return

        val entries = AutoPinFormat.parse(proxyAutoPinned).toMutableMap()

        if (entries.remove(AutoPinFormat.key(profileUuid, group)) != null)
            proxyAutoPinned = AutoPinFormat.serialize(entries)
    }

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
    // This is the global default; a profile can override it below
    // (e.g. a profile with residential nodes tests less often).
    var proxyAutoTestIntervalSec: Int by store.int(
        key = "proxy_auto_test_interval_sec",
        defaultValue = 0
    )

    // Per-profile auto test interval overrides, stored as
    // "uuid=seconds,uuid=seconds". A profile without an entry uses
    // the global default above; an explicit 0 means off for that
    // profile even if the global default is on.
    private var proxyAutoTestIntervalByProfile: String by store.string(
        key = "proxy_auto_test_interval_by_profile",
        defaultValue = ""
    )

    fun proxyAutoTestIntervalSecFor(profileUuid: String?): Int {
        if (!profileUuid.isNullOrEmpty()) {
            for (entry in proxyAutoTestIntervalByProfile.split(',')) {
                val parts = entry.split('=', limit = 2)

                if (parts.size == 2 && parts[0] == profileUuid)
                    return parts[1].toIntOrNull() ?: proxyAutoTestIntervalSec
            }
        }

        return proxyAutoTestIntervalSec
    }

    fun setProxyAutoTestIntervalSecFor(profileUuid: String?, intervalSec: Int) {
        if (profileUuid.isNullOrEmpty()) {
            proxyAutoTestIntervalSec = intervalSec

            return
        }

        val entries = proxyAutoTestIntervalByProfile
            .split(',')
            .filter { it.isNotEmpty() && !it.startsWith("$profileUuid=") }
            .toMutableList()

        entries.add("$profileUuid=$intervalSec")

        proxyAutoTestIntervalByProfile = entries.joinToString(",")
    }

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

    // WebDAV backup (e.g. Jianguoyun). The app password is stored
    // only on this device: it is stripped from the backup zip and
    // written back after a restore so the current config survives.
    var webdavUrl: String by store.string(
        key = "webdav_url",
        defaultValue = "https://dav.jianguoyun.com/dav/"
    )

    var webdavUsername: String by store.string(
        key = "webdav_username",
        defaultValue = ""
    )

    var webdavPassword: String by store.string(
        key = "webdav_password",
        defaultValue = ""
    )

    var webdavFolder: String by store.string(
        key = "webdav_folder",
        defaultValue = "cmfa-backup"
    )

    // 0 = off, 1 = daily, 7 = weekly.
    var webdavAutoIntervalDays: Int by store.int(
        key = "webdav_auto_interval_days",
        defaultValue = 0
    )

    var webdavLastBackupAt: Long by store.long(
        key = "webdav_last_backup_at",
        defaultValue = 0L
    )

    var webdavLastBackupResult: String by store.string(
        key = "webdav_last_backup_result",
        defaultValue = ""
    )

    // Set before the process restart that finishes a restore when
    // Clash was running; MainActivity starts Clash once and clears.
    var webdavRestartClash: Boolean by store.boolean(
        key = "webdav_restart_clash",
        defaultValue = false
    )

    // Delay results kept across profile switches. Kernel delay
    // history is in-memory only and is lost when a profile switch
    // reloads the config (proxies are rebuilt), so the last known
    // delay per profile + proxy name is persisted here and merged
    // back into the list until the node is re-tested on schedule.
    // Stored as "uuid|urlEncode(name)=delay:lastTestAt,..." in
    // least-recently-updated order, capped so stale entries from
    // deleted profiles/nodes age out. No expiry: an old delay is
    // still shown until a re-test replaces it.
    class DelayCacheEntry(val delay: Int, val lastTestAt: Long)

    private var proxyDelayCache: String by store.string(
        key = "proxy_delay_cache",
        defaultValue = ""
    )

    private var delayCacheLoaded = false
    private val delayCacheEntries = LinkedHashMap<String, DelayCacheEntry>()

    private fun loadDelayCache() {
        if (delayCacheLoaded)
            return

        delayCacheLoaded = true

        for (entry in proxyDelayCache.split(',')) {
            val parts = entry.split('=', limit = 2)

            if (parts.size != 2)
                continue

            val values = parts[1].split(':', limit = 2)
            val delay = values.getOrNull(0)?.toIntOrNull()
            val lastTestAt = values.getOrNull(1)?.toLongOrNull()

            if (delay != null && lastTestAt != null)
                delayCacheEntries[parts[0]] = DelayCacheEntry(delay, lastTestAt)
        }
    }

    // Cached delays for one profile, keyed by proxy name. Empty when
    // there is no active profile, so results never leak across
    // profiles.
    fun proxyDelayCacheFor(profileUuid: String?): Map<String, DelayCacheEntry> {
        if (profileUuid.isNullOrEmpty())
            return emptyMap()

        loadDelayCache()

        val prefix = "$profileUuid|"
        val result = mutableMapOf<String, DelayCacheEntry>()

        for ((key, entry) in delayCacheEntries) {
            if (key.startsWith(prefix)) {
                val name = try {
                    URLDecoder.decode(key.removePrefix(prefix), "UTF-8")
                } catch (e: Exception) {
                    continue
                }

                result[name] = entry
            }
        }

        return result
    }

    // Records results that are newer than what is cached. Callers
    // skip this during test polling to avoid writing on every
    // progressive refresh; the final reload after a test writes.
    fun updateProxyDelayCache(
        profileUuid: String?,
        updates: Map<String, DelayCacheEntry>
    ) {
        if (profileUuid.isNullOrEmpty() || updates.isEmpty())
            return

        loadDelayCache()

        var changed = false

        for ((name, entry) in updates) {
            val key = "$profileUuid|" + URLEncoder.encode(name, "UTF-8")
            val existing = delayCacheEntries[key]

            if (existing == null || entry.lastTestAt > existing.lastTestAt) {
                // Re-insert so updated entries move to the newest end.
                delayCacheEntries.remove(key)
                delayCacheEntries[key] = entry
                changed = true
            }
        }

        if (!changed)
            return

        while (delayCacheEntries.size > DELAY_CACHE_LIMIT) {
            val eldest = delayCacheEntries.keys.iterator().next()

            delayCacheEntries.remove(eldest)
        }

        proxyDelayCache = delayCacheEntries.entries.joinToString(",") { (key, entry) ->
            "$key=${entry.delay}:${entry.lastTestAt}"
        }
    }

    // Real download speed results, kept like the delay cache:
    // per profile UUID + proxy name, peak MB/s + measured time,
    // capped at SpeedCacheFormat.LIMIT entries. Lives in ui.xml,
    // so WebDAV backup carries it (only webdav_password is
    // stripped from ui.xml, see BackupManager).
    private var proxySpeedCache: String by store.string(
        key = "proxy_speed_cache",
        defaultValue = ""
    )

    private var speedCacheLoaded = false
    private val speedCacheEntries = LinkedHashMap<String, SpeedCacheEntry>()

    private fun loadSpeedCache() {
        if (speedCacheLoaded)
            return

        speedCacheLoaded = true
        speedCacheEntries.putAll(SpeedCacheFormat.parse(proxySpeedCache))
    }

    // Stored speeds for one profile, keyed by proxy name. Empty
    // when there is no active profile, so results never leak
    // across profiles.
    fun proxySpeedCacheFor(profileUuid: String?): Map<String, SpeedCacheEntry> {
        if (profileUuid.isNullOrEmpty())
            return emptyMap()

        loadSpeedCache()

        val result = mutableMapOf<String, SpeedCacheEntry>()

        for ((key, entry) in speedCacheEntries) {
            val name = SpeedCacheFormat.nameOf(key, profileUuid) ?: continue

            result[name] = entry
        }

        return result
    }

    fun proxySpeedFor(profileUuid: String?, name: String): SpeedCacheEntry? {
        if (profileUuid.isNullOrEmpty())
            return null

        loadSpeedCache()

        return speedCacheEntries[SpeedCacheFormat.key(profileUuid, name)]
    }

    // Records results that are newer than what is cached. Failed
    // or cancelled tests must not be recorded: the previous result
    // stays until a successful test replaces it.
    fun updateProxySpeedCache(
        profileUuid: String?,
        updates: Map<String, SpeedCacheEntry>
    ) {
        if (profileUuid.isNullOrEmpty() || updates.isEmpty())
            return

        loadSpeedCache()

        if (SpeedCacheFormat.merge(speedCacheEntries, profileUuid, updates))
            proxySpeedCache = SpeedCacheFormat.serialize(speedCacheEntries)
    }

    fun recordProxySpeed(
        profileUuid: String?,
        name: String,
        mbps: Double,
        lastTestAt: Long = System.currentTimeMillis()
    ) {
        updateProxySpeedCache(
            profileUuid,
            mapOf(name to SpeedCacheEntry(mbps, lastTestAt))
        )
    }

    // Selected speed test source id (see app SpeedTestSource),
    // global rather than per profile. Empty means the default.
    var proxySpeedTestSource: String by store.string(
        key = "proxy_speed_test_source",
        defaultValue = ""
    )

    // Download window per profile, stored as "uuid=seconds,...".
    // A profile without an entry uses SpeedTestDuration.DEFAULT_SEC.
    private var proxySpeedTestDurationByProfile: String by store.string(
        key = "proxy_speed_test_duration_by_profile",
        defaultValue = ""
    )

    fun proxySpeedTestDurationSecFor(profileUuid: String?): Int {
        if (!profileUuid.isNullOrEmpty()) {
            for (entry in proxySpeedTestDurationByProfile.split(',')) {
                val parts = entry.split('=', limit = 2)

                if (parts.size == 2 && parts[0] == profileUuid)
                    return SpeedTestDuration.sanitize(
                        parts[1].toIntOrNull() ?: SpeedTestDuration.DEFAULT_SEC
                    )
            }
        }

        return SpeedTestDuration.DEFAULT_SEC
    }

    fun setProxySpeedTestDurationSecFor(profileUuid: String?, durationSec: Int) {
        if (profileUuid.isNullOrEmpty())
            return

        val entries = proxySpeedTestDurationByProfile
            .split(',')
            .filter { it.isNotEmpty() && !it.startsWith("$profileUuid=") }
            .toMutableList()

        entries.add("$profileUuid=${SpeedTestDuration.sanitize(durationSec)}")

        proxySpeedTestDurationByProfile = entries.joinToString(",")
    }

    // Automatic flag prefix on proxy display names, per profile
    // (default off): "uuid=1,uuid=0". Manual flag choices below
    // apply whether or not auto-flag is on.
    private var proxyAutoFlagByProfile: String by store.string(
        key = "proxy_auto_flag_by_profile",
        defaultValue = ""
    )

    fun autoFlagFor(profileUuid: String?): Boolean {
        if (profileUuid.isNullOrEmpty())
            return false

        for (entry in proxyAutoFlagByProfile.split(',')) {
            val parts = entry.split('=', limit = 2)

            if (parts.size == 2 && parts[0] == profileUuid)
                return parts[1] == "1"
        }

        return false
    }

    fun setAutoFlagFor(profileUuid: String?, enabled: Boolean) {
        if (profileUuid.isNullOrEmpty())
            return

        val entries = proxyAutoFlagByProfile
            .split(',')
            .filter { it.isNotEmpty() && !it.startsWith("$profileUuid=") }
            .toMutableList()

        entries.add("$profileUuid=${if (enabled) 1 else 0}")

        proxyAutoFlagByProfile = entries.joinToString(",")
    }

    // Manual flag choices per profile + proxy (see
    // FlagOverrideFormat). In ui.xml, so WebDAV backup carries
    // them.
    private var proxyFlagOverrides: String by store.string(
        key = "proxy_flag_overrides",
        defaultValue = ""
    )

    fun flagOverridesFor(profileUuid: String?): Map<String, String> {
        if (profileUuid.isNullOrEmpty())
            return emptyMap()

        val result = mutableMapOf<String, String>()

        for ((key, code) in FlagOverrideFormat.parse(proxyFlagOverrides)) {
            val name = FlagOverrideFormat.nameOf(key, profileUuid)
                ?: continue

            result[name] = code
        }

        return result
    }

    // code null restores automatic detection; ProxyFlags.NONE
    // means explicitly no flag.
    fun setFlagOverrideFor(profileUuid: String?, name: String, code: String?) {
        if (profileUuid.isNullOrEmpty())
            return

        val entries = FlagOverrideFormat.parse(proxyFlagOverrides)
            .toMutableMap()
        val key = FlagOverrideFormat.key(profileUuid, name)

        if (code == null) {
            entries.remove(key)
        } else {
            entries[key] = code
        }

        proxyFlagOverrides = FlagOverrideFormat.serialize(entries)
    }

    // Exit-IP lookup results per profile + proxy (see
    // ExitGeoFormat). In ui.xml, so WebDAV backup carries them;
    // the node info page shows the cached result and automatic
    // flags fall back to the cached country code.
    private var proxyExitGeo: String by store.string(
        key = "proxy_exit_geo",
        defaultValue = ""
    )

    private var exitGeoLoaded = false
    private val exitGeoEntries = LinkedHashMap<String, ExitGeoEntry>()

    private fun loadExitGeo() {
        if (exitGeoLoaded)
            return

        exitGeoLoaded = true
        exitGeoEntries.putAll(ExitGeoFormat.parse(proxyExitGeo))
    }

    fun exitGeoFor(profileUuid: String?): Map<String, ExitGeoEntry> {
        if (profileUuid.isNullOrEmpty())
            return emptyMap()

        loadExitGeo()

        val result = mutableMapOf<String, ExitGeoEntry>()

        for ((key, entry) in exitGeoEntries) {
            val name = ExitGeoFormat.nameOf(key, profileUuid) ?: continue

            result[name] = entry
        }

        return result
    }

    fun exitGeoEntryFor(profileUuid: String?, name: String): ExitGeoEntry? {
        if (profileUuid.isNullOrEmpty())
            return null

        loadExitGeo()

        return exitGeoEntries[ExitGeoFormat.key(profileUuid, name)]
    }

    fun recordExitGeo(
        profileUuid: String?,
        name: String,
        entry: ExitGeoEntry,
    ) {
        if (profileUuid.isNullOrEmpty())
            return

        loadExitGeo()

        if (ExitGeoFormat.merge(exitGeoEntries, profileUuid, mapOf(name to entry)))
            proxyExitGeo = ExitGeoFormat.serialize(exitGeoEntries)
    }

    // Clipboard auto-paste for link inputs: "" = not asked yet,
    // "allow" = fill the clipboard URL in on open, "deny" = never
    // read the clipboard and never ask again. In ui.xml, so
    // WebDAV backup carries the choice.
    var clipboardAutoPaste: String by store.string(
        key = "clipboard_auto_paste",
        defaultValue = ""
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
        private const val DELAY_CACHE_LIMIT = 3000

        val Context.mainActivityAlias: ComponentName
            get() = ComponentName(this, "com.github.kr328.clash.MainActivityAlias")
    }
}