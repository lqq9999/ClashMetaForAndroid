package com.github.kr328.clash.design.component

import android.content.Context
import android.text.InputType
import android.view.MenuItem
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.widget.PopupMenu
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.github.kr328.clash.core.model.ProxySort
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
            R.id.default_ -> {
                uiStore.proxySort = ProxySort.Default

                requests.trySend(ProxyDesign.Request.ReloadAll)
            }
            R.id.name -> {
                uiStore.proxySort = ProxySort.Title

                requests.trySend(ProxyDesign.Request.ReloadAll)
            }
            R.id.delay -> {
                uiStore.proxySort = ProxySort.Delay

                requests.trySend(ProxyDesign.Request.ReloadAll)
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

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, 0, padding, 0)

            addView(label(R.string.delay_test_url))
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
            findItem(R.id.auto_sort_by_delay).isChecked = uiStore.proxyAutoSortByDelay
            findItem(R.id.auto_test_on_enter).isChecked = uiStore.proxyAutoTestOnEnter

            when (uiStore.proxyLine){
                1 -> findItem(R.id.single).isChecked = true
                2 -> findItem(R.id.doubles).isChecked = true
                3 -> findItem(R.id.multiple).isChecked = true
            }

            when (uiStore.proxySort) {
                ProxySort.Default -> findItem(R.id.default_).isChecked = true
                ProxySort.Title -> findItem(R.id.name).isChecked = true
                ProxySort.Delay -> findItem(R.id.delay).isChecked = true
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
