package com.github.kr328.clash.core.model

import android.os.Parcel
import android.os.Parcelable
import com.github.kr328.clash.core.util.Parcelizer
import kotlinx.serialization.Serializable

// Snapshot of the real download speed test running in the kernel:
// start one test, poll this state for progress, cancel any time.
// The finished state stays readable until the next test starts.
// Success is done with an empty errorCode; peakMBps is the best
// 1-second window rate in decimal MB/s. Error codes are stable
// strings (cancelled, not_found, unsupported, invalid_url, dns,
// refused, timeout, tls, http, reset, empty, dial, unknown) that
// the UI maps to plain language; errorMessage is the raw error.
@Serializable
data class SpeedTestState(
    val running: Boolean = false,
    val done: Boolean = false,
    val name: String = "",
    val url: String = "",
    val currentMBps: Double = 0.0,
    val peakMBps: Double = 0.0,
    val bytes: Long = 0,
    val elapsedMs: Long = 0,
    val errorCode: String = "",
    val errorMessage: String = "",
    val httpStatus: Int = 0,
) : Parcelable {
    val succeeded: Boolean
        get() = done && errorCode.isEmpty()

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        Parcelizer.encodeToParcel(serializer(), parcel, this)
    }

    override fun describeContents(): Int {
        return 0
    }

    companion object CREATOR : Parcelable.Creator<SpeedTestState> {
        override fun createFromParcel(parcel: Parcel): SpeedTestState {
            return Parcelizer.decodeFromParcel(serializer(), parcel)
        }

        override fun newArray(size: Int): Array<SpeedTestState?> {
            return arrayOfNulls(size)
        }
    }
}
