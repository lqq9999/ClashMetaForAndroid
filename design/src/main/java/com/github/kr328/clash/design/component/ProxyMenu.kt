package com.github.kr328.clash.design.component

import android.content.Context
import android.text.InputType
import android.view.MenuItem
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.widget.PopupMenu
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.github.kr328.clash.design.store.ProxySortMode
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.design.ProxyDesign
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.store.UiStore
import kotlinx.coroutines.channels.Channel

class ProxyMenu(
    private val context: Context,
    menuView: View,
    mode: TunnelState.Mode?,
    private val uiStore: UiStore,
    private val requests: Channel<ProxyDesign.Request>,
    // Active profile: the auto test interval in the settings dialog
    // applies to this profile only, not globally.
    private val activeProfileUuid: String? = null,
    private val activeProfileName: String? = null,
    private val updateConfig: () -> Unit,
) : PopupMenu.OnMenuItemClickListener {
    private val menu = PopupMenu(context, menuView)

    fun show() {
        menu.show()
    }

    // While a real speed test runs (possibly with its progress
    // dialog closed), the menu offers an entry to reopen it.
    fun setSpeedTesting(running: Boolean) {
        menu.menu.findItem(R.id.speed_test_running)?.isVisible = running
    }

    override fun onMenuItemClick(item: MenuItem): Boolean {
        item.isChecked = !item.isChecked

        when (item.itemId) {
            R.id.not_selectable -> {
                uiStore.proxyExcludeNotSelectable = item.isChecked

                requests.trySend(ProxyDesign.Request.ReLaunch)
            }
            R.id.single -> {
                uiStore.proxyLine = 1

                updateConfig()

                requests.trySend(ProxyDesign.Request.ReloadAll)
            }
            R.id.doubles -> {
                uiStore.proxyLine = 2

                updateConfig()

                requests.trySend(ProxyDesign.Request.ReloadAll)
            }
            R.id.multiple -> {
                uiStore.proxyLine = 3

                updateConfig()

                requests.trySend(ProxyDesign.Request.ReloadAll)
            }
            R.id.sort_combined -> {
                uiStore.proxySortMode = ProxySortMode.Combined

                requests.trySend(ProxyDesign.Request.ReloadAll)
            }
            R.id.sort_pinned_combined -> {
                uiStore.proxySortMode = ProxySortMode.PinnedCombined

                requests.trySend(ProxyDesign.Request.ReloadAll)
            }
            R.id.delay -> {
                uiStore.proxySortMode = ProxySortMode.Delay

                requests.trySend(ProxyDesign.Request.ReloadAll)
            }
            R.id.sort_speed -> {
                uiStore.proxySortMode = ProxySortMode.Speed

                requests.trySend(ProxyDesign.Request.ReloadAll)
            }
            R.id.default_ -> {
                uiStore.proxySortMode = ProxySortMode.Default

                requests.trySend(ProxyDesign.Request.ReloadAll)
            }
            R.id.name -> {
                uiStore.proxySortMode = ProxySortMode.Name

                requests.trySend(ProxyDesign.Request.ReloadAll)
            }
            R.id.speed_test_all -> {
                requests.trySend(ProxyDesign.Request.SpeedTestAll)
            }
            R.id.speed_test_missing -> {
                requests.trySend(ProxyDesign.Request.SpeedTestMissing)
            }
            R.id.speed_test_source -> {
                requests.trySend(ProxyDesign.Request.SpeedTestSource)
            }
            R.id.speed_test_duration -> {
                requests.trySend(ProxyDesign.Request.SpeedTestDuration)
            }
            R.id.speed_test_running -> {
                requests.trySend(ProxyDesign.Request.SpeedTestProgress)
            }
            R.id.combined_select -> {
                uiStore.proxyCombinedSelect = item.isChecked

                requests.trySend(
                    ProxyDesign.Request.CombinedSelect(item.isChecked)
                )
            }
            R.id.dont_modify -> {
                requests.trySend(ProxyDesign.Request.PatchMode(null))
            }
            R.id.direct_mode -> {
                requests.trySend(ProxyDesign.Request.PatchMode(TunnelState.Mode.Direct))
            }
            R.id.global_mode -> {
                requests.trySend(ProxyDesign.Request.PatchMode(TunnelState.Mode.Global))
            }
            R.id.rule_mode -> {
                requests.trySend(ProxyDesign.Request.PatchMode(TunnelState.Mode.Rule))
            }
            R.id.delay_test_settings -> {
                showDelayTestSettings()
            }
            R.id.hide_timeout -> {
                uiStore.proxyHideTimeout = item.isChecked

                requests.trySend(ProxyDesign.Request.ReloadAll)
            }
            R.id.auto_flag -> {
                uiStore.setAutoFlagFor(activeProfileUuid, item.isChecked)

                requests.trySend(ProxyDesign.Request.ReloadAll)
            }
            R.id.auto_sort_by_delay -> {
                uiStore.proxyAutoSortByDelay = item.isChecked
            }
            R.id.auto_test_on_enter -> {
                uiStore.proxyAutoTestOnEnter = item.isChecked
            }
            else -> return false
        }

        return true
    }

    private fun showDelayTestSettings() {
        val density = context.resources.displayMetrics.density
        val padding = (20 * density).toInt()
        val spacing = (12 * density).toInt()

        fun label(resId: Int): TextView {
            return TextView(context).apply {
                setText(resId)
                setPadding(0, spacing, 0, 0)
            }
        }

        val urlInput = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            hint = context.getString(R.string.delay_test_url_hint)
            setText(uiStore.proxyTestUrl)
            setSelection(text.length)
        }

        val timeoutInput = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
            setText(uiStore.proxyTestTimeoutSec.toString())
            setSelection(text.length)
        }

        val intervals = listOf(0, 30, 60, 300, 600, 1800)
        val intervalLabels = listOf(
            R.string.auto_test_off,
            R.string.auto_test_30s,
            R.string.auto_test_1m,
            R.string.auto_test_5m,
            R.string.auto_test_10m,
            R.string.auto_test_30m
        )
        val currentInterval =
            uiStore.proxyAutoTestIntervalSecFor(activeProfileUuid)
        val intervalGroup = RadioGroup(context).apply {
            orientation = RadioGroup.VERTICAL

            intervals.forEachIndexed { index, interval ->
                addView(RadioButton(context).apply {
                    id = View.generateViewId()
                    tag = interval
                    setText(intervalLabels[index])
                    isChecked = currentInterval == interval
                })
            }
        }

        // The interval applies to the active profile only; say which
        // one so it is clear what is being configured.
        val intervalLabel = TextView(context).apply {
            text = if (activeProfileName.isNullOrEmpty()) {
                context.getString(R.string.delay_auto_test_interval)
            } else {
                context.getString(
                    R.string.delay_auto_test_interval_for_profile,
                    activeProfileName.orEmpty()
                )
            }
            setPadding(0, spacing, 0, 0)
        }

        // Quick-fill presets for the test URL; tapping one only
        // fills the field, the user can still edit it by hand and
        // nothing is migrated automatically.
        val presets = listOf(
            "Cloudflare" to "https://cp.cloudflare.com/generate_204",
            "Google" to "https://www.gstatic.com/generate_204",
            "微软" to "https://www.msftconnecttest.com/connecttest.txt",
            "Apple" to "https://captive.apple.com/hotspot-detect.html",
        )
        val presetRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL

            presets.forEach { (name, url) ->
                addView(Button(context).apply {
                    text = name
                    textSize = 13f
                    isAllCaps = false
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    )
                    setOnClickListener {
                        urlInput.setText(url)
                        urlInput.setSelection(url.length)
                    }
                })
            }
        }

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, 0, padding, 0)

            addView(label(R.string.delay_test_url))
            addView(presetRow)
            addView(urlInput)
            addView(label(R.string.delay_test_timeout_sec))
            addView(timeoutInput)
            addView(intervalLabel)
            addView(intervalGroup)
        }

        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.delay_test_settings)
            .setView(ScrollView(context).apply { addView(content) })
            .setPositiveButton(R.string.save) { _, _ ->
                uiStore.proxyTestUrl = urlInput.text.toString().trim()
                uiStore.proxyTestTimeoutSec =
                    timeoutInput.text.toString().toIntOrNull()?.coerceIn(1, 30) ?: 5

                val checked = intervalGroup.findViewById<RadioButton>(
                    intervalGroup.checkedRadioButtonId
                )
                uiStore.setProxyAutoTestIntervalSecFor(
                    activeProfileUuid,
                    checked?.tag as? Int ?: 0
                )

                requests.trySend(ProxyDesign.Request.ReloadAll)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    init {
        menu.menuInflater.inflate(R.menu.menu_proxy, menu.menu)

        menu.menu.apply {
            findItem(R.id.not_selectable).isChecked = uiStore.proxyExcludeNotSelectable
            findItem(R.id.hide_timeout).isChecked = uiStore.proxyHideTimeout
            findItem(R.id.auto_flag).isChecked =
                uiStore.autoFlagFor(activeProfileUuid)
            findItem(R.id.auto_sort_by_delay).isChecked = uiStore.proxyAutoSortByDelay
            findItem(R.id.auto_test_on_enter).isChecked = uiStore.proxyAutoTestOnEnter

            when (uiStore.proxyLine){
                1 -> findItem(R.id.single).isChecked = true
                2 -> findItem(R.id.doubles).isChecked = true
                3 -> findItem(R.id.multiple).isChecked = true
            }

            findItem(R.id.combined_select).isChecked = uiStore.proxyCombinedSelect

            when (uiStore.proxySortMode) {
                ProxySortMode.Combined ->
                    findItem(R.id.sort_combined).isChecked = true
                ProxySortMode.PinnedCombined ->
                    findItem(R.id.sort_pinned_combined).isChecked = true
                ProxySortMode.Delay -> findItem(R.id.delay).isChecked = true
                ProxySortMode.Speed -> findItem(R.id.sort_speed).isChecked = true
                ProxySortMode.Default -> findItem(R.id.default_).isChecked = true
                ProxySortMode.Name -> findItem(R.id.name).isChecked = true
            }

            when (mode) {
                null -> findItem(R.id.dont_modify).isChecked = true
                TunnelState.Mode.Direct -> findItem(R.id.direct_mode).isChecked = true
                TunnelState.Mode.Global -> findItem(R.id.global_mode).isChecked = true
                TunnelState.Mode.Rule -> findItem(R.id.rule_mode).isChecked = true
                else -> {}
            }
        }

        menu.setOnMenuItemClickListener(this)
    }
}
