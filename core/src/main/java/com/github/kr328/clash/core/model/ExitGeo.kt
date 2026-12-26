package com.github.kr328.clash.core.model

import android.os.Parcel
import android.os.Parcelable
import com.github.kr328.clash.core.util.Parcelizer
import kotlinx.serialization.Serializable

// Exit-IP ("landing region") lookup result for one proxy, from
// the Go tunnel.QueryExitGeo: seven IP-intelligence sources are
// queried in parallel through the node itself (independent dials,
// the selected node never changes), country is majority-voted
// with dissent named, and cleanliness is clean / fair / dirty /
// unknown with a plain-language basis in cleanDetail. Success is
// an empty errorCode; error codes are not_found, unsupported
// (reject-style proxy) and all_failed.
@Serializable
data class ExitGeo(
    val name: String = "",
    val leafName: String = "",
    val ip: String = "",
    val countryCode: String = "",
    val country: String = "",
    val city: String = "",
    val isp: String = "",
    val timezone: String = "",
    val connectionType: String = "",
    val cleanliness: String = "unknown",
    val cleanDetail: String = "",
    val voteDetail: String = "",
    val sourcesOk: Int = 0,
    val sourcesTotal: Int = 6,
    val errorCode: String = "",
    val errorMessage: String = "",
    val checkedAt: Long = 0,
) : Parcelable {
    val succeeded: Boolean
        get() = errorCode.isEmpty()

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        Parcelizer.encodeToParcel(serializer(), parcel, this)
    }

    override fun describeContents(): Int {
        return 0
    }

    companion object CREATOR : Parcelable.Creator<ExitGeo> {
        override fun createFromParcel(parcel: Parcel): ExitGeo {
            return Parcelizer.decodeFromParcel(serializer(), parcel)
        }

        override fun newArray(size: Int): Array<ExitGeo?> {
            return arrayOfNulls(size)
        }
    }
}
