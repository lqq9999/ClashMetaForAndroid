package com.github.kr328.clash.core.model

import android.os.Parcel
import android.os.Parcelable
import com.github.kr328.clash.core.util.Parcelizer
import kotlinx.serialization.Serializable

@Serializable
data class Proxy(
    val name: String,
    val title: String,
    val subtitle: String,
    val type: String,
    val delay: Int,
    val tested: Boolean = false,
    var isGroup: Boolean,
    // Unix-milli time of the delay history entry the displayed delay
    // came from, 0 when never tested. History is per proxy in the
    // kernel and shared across groups, so this tells whether the
    // displayed delay is still fresh no matter which group tested it.
    val lastTestAt: Long = 0,
    // Effective dialer-proxy (chain front group or single proxy)
    // reported by the kernel, "" when none. Shown as a marker on
    // the proxy card.
    val dialerProxy: String = "",
    // Proxy-provider this proxy came from, "" for proxies: list
    // entries and groups. Provider proxies cannot be a chain
    // front (kernel dialer-proxy validation excludes them), so
    // the chain picker keeps them out of the single-node list.
    val providerName: String = "",
) : Parcelable {
    override fun writeToParcel(parcel: Parcel, flags: Int) {
        Parcelizer.encodeToParcel(serializer(), parcel, this)
    }

    override fun describeContents(): Int {
        return 0
    }

    companion object CREATOR : Parcelable.Creator<Proxy> {
        override fun createFromParcel(parcel: Parcel): Proxy {
            return Parcelizer.decodeFromParcel(serializer(), parcel)
        }

        override fun newArray(size: Int): Array<Proxy?> {
            return arrayOfNulls(size)
        }
    }
}
