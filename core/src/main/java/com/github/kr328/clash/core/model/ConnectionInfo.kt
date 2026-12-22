package com.github.kr328.clash.core.model

import android.os.Parcel
import android.os.Parcelable
import com.github.kr328.clash.common.util.createListFromParcelSlice
import com.github.kr328.clash.common.util.writeToParcelSlice
import com.github.kr328.clash.core.util.Parcelizer
import kotlinx.serialization.Serializable

// One live connection from the kernel statistic snapshot.
// appPackage/appLabel are filled in by the service process, which
// resolves the owning app from the source address; empty when the
// owner cannot be determined.
@Serializable
data class ConnectionInfo(
    val id: String = "",
    val network: String = "",
    val host: String = "",
    val destinationIP: String = "",
    val destinationPort: Int = 0,
    val sourceIP: String = "",
    val sourcePort: Int = 0,
    val rule: String = "",
    val rulePayload: String = "",
    val chains: List<String> = emptyList(),
    val upload: Long = 0,
    val download: Long = 0,
    val start: Long = 0,
    val uid: Int = 0,
    val process: String = "",
    var appPackage: String = "",
    var appLabel: String = "",
) : Parcelable {
    override fun writeToParcel(parcel: Parcel, flags: Int) {
        Parcelizer.encodeToParcel(serializer(), parcel, this)
    }

    override fun describeContents(): Int {
        return 0
    }

    companion object CREATOR : Parcelable.Creator<ConnectionInfo> {
        override fun createFromParcel(parcel: Parcel): ConnectionInfo {
            return Parcelizer.decodeFromParcel(serializer(), parcel)
        }

        override fun newArray(size: Int): Array<ConnectionInfo?> {
            return arrayOfNulls(size)
        }
    }
}

class ConnectionList(data: List<ConnectionInfo>) : List<ConnectionInfo> by data, Parcelable {
    constructor(parcel: Parcel) : this(ConnectionInfo.createListFromParcelSlice(parcel, 0, 50))

    override fun describeContents(): Int {
        return 0
    }

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        return writeToParcelSlice(parcel, flags)
    }

    companion object CREATOR : Parcelable.Creator<ConnectionList> {
        override fun createFromParcel(parcel: Parcel): ConnectionList {
            return ConnectionList(parcel)
        }

        override fun newArray(size: Int): Array<ConnectionList?> {
            return arrayOfNulls(size)
        }
    }
}
