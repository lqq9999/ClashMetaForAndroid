package com.github.kr328.clash.design.component

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import com.github.kr328.clash.core.model.Proxy
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.model.ProxyState
import kotlin.math.absoluteValue
import kotlin.math.max

// Real-speed label for one card, computed by the activity from
// the stored speed cache (text, ratio color, stale fade). Empty
// text means no result to show; a failed test shows an em dash.
data class SpeedDisplay(
    val text: String = "",
    val color: Int = 0,
    val alpha: Int = 255,
)

class ProxyViewState(
    val config: ProxyViewConfig,
    // Var so a refresh with the same proxies in the same order can
    // update the existing states in place (see ProxyPageAdapter)
    // instead of rebinding every card.
    var proxy: Proxy,
    private val parent: ProxyState,
    private val link: ProxyState?,
    var testing: Boolean = false
) {
    val paint = Paint()
    val rect = Rect()
    val path = Path()

    var title: String = ""
    var subtitle: String = ""
    var delayText: String = ""
    // Pinned in a url-test/fallback group (shown with a pin marker).
    var pinned: Boolean = false
    // Manually top-pinned in this group (subtitle marker).
    var topPinned: Boolean = false
    var speed: SpeedDisplay = SpeedDisplay()
    var delayColor: Int = config.unselectedControl
    var background: Int = config.unselectedBackground
    var controls: Int = config.unselectedControl

    private var delay: Int = 0
    private var delayType: String = ""
    private var tested: Boolean = false
    private var wasTesting: Boolean = false
    private var selected: Boolean = false
    private var parentNow: String = ""
    private var parentFixed: String = ""
    private var linkNow: String? = null

    private var lastFrameTime = System.currentTimeMillis()

    fun update(snap: Boolean): Boolean {
        val frameTime = System.currentTimeMillis()
        var invalidate = false

        if (proxy.isGroup) {
            title = proxy.name

            if (link == null) {
                subtitle = proxy.type
            } else {
                if (linkNow !== link.now) {
                    linkNow = link.now

                    subtitle = "%s(%s)".format(
                        proxy.type,
                        link.now.ifEmpty { "*" }
                    )
                }
            }
        } else {
            title = proxy.title
            // Chain front marker first, so it stays visible
            // even when the subtitle is truncated on narrow cards.
            val base = if (proxy.dialerProxy.isNotEmpty()) {
                "⛓${proxy.dialerProxy} · ${proxy.subtitle}"
            } else {
                proxy.subtitle
            }
            subtitle = if (topPinned) "⬆置顶 · $base" else base
        }

        if (delay != proxy.delay || delayType != proxy.type ||
            tested != proxy.tested || wasTesting != testing
        ) {
            delay = proxy.delay
            delayType = proxy.type
            tested = proxy.tested
            wasTesting = testing

            if (proxy.type == "Reject" || proxy.type == "RejectDrop") {
                // REJECT always "times out" by design; showing a
                // timeout label (or testing dots) on it is just noise.
                delayText = ""
                delayColor = config.unselectedControl
            } else if (testing) {
                delayText = "…"
                delayColor = config.unselectedControl
            } else {
                // Color grade: green < 200ms, yellow-green < 500ms,
                // orange < 1000ms, red above that; a tested proxy with no
                // delay is a timeout, an untested one shows nothing.
                when {
                    !proxy.tested -> {
                        delayText = ""
                        delayColor = config.unselectedControl
                    }
                    proxy.delay >= 65535 -> {
                        delayText = config.context.getString(R.string.delay_timeout)
                        delayColor = Color.rgb(0xE5, 0x39, 0x35)
                    }
                    proxy.delay < 200 -> {
                        delayText = proxy.delay.toString()
                        delayColor = Color.rgb(0x43, 0xA0, 0x47)
                    }
                    proxy.delay < 500 -> {
                        delayText = proxy.delay.toString()
                        delayColor = Color.rgb(0xC0, 0xCA, 0x33)
                    }
                    proxy.delay < 1000 -> {
                        delayText = proxy.delay.toString()
                        delayColor = Color.rgb(0xFB, 0x8C, 0x00)
                    }
                    else -> {
                        delayText = proxy.delay.toString()
                        delayColor = Color.rgb(0xE5, 0x39, 0x35)
                    }
                }
            }
        }

        if (parentNow !== parent.now) {
            parentNow = parent.now
            selected = proxy.name == parent.now
        }

        if (parentFixed !== parent.fixed) {
            parentFixed = parent.fixed

            val newPinned = parent.fixed.isNotEmpty() && proxy.name == parent.fixed

            if (pinned != newPinned) {
                pinned = newPinned
                invalidate = true
            }
        }

        controls = if (selected) config.selectedControl else config.unselectedControl

        if (snap) {
            background = if (selected) config.selectedBackground else config.unselectedBackground
        } else {
            val target = if (selected) config.selectedBackground else config.unselectedBackground

            if (background != target) {
                val sa = Color.alpha(background)
                val sr = Color.red(background)
                val sg = Color.green(background)
                val sb = Color.blue(background)

                val ta = Color.alpha(target)
                val tr = Color.red(target)
                val tg = Color.green(target)
                val tb = Color.blue(target)

                val da = ta - sa
                val dr = tr - sr
                val dg = tg - sg
                val db = tb - sb

                val max = max(
                    da.absoluteValue,
                    max(
                        dr.absoluteValue,
                        max(
                            dg.absoluteValue,
                            db.absoluteValue
                        )
                    )
                )

                val frameOffset = frameTime - lastFrameTime

                val colorOffset = (frameOffset / max.toFloat().coerceAtLeast(0.001f))
                    .coerceIn(0.0f, 1.0f)

                background = if (colorOffset > 0.999f) {
                    target
                } else {
                    Color.argb(
                        (sa + da * colorOffset).toInt(),
                        (sr + dr * colorOffset).toInt(),
                        (sg + dg * colorOffset).toInt(),
                        (sb + db * colorOffset).toInt()
                    )
                }

                invalidate = true
            }
        }

        lastFrameTime = frameTime

        return invalidate
    }
}