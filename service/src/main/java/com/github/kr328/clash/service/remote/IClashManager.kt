package com.github.kr328.clash.service.remote

import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.*
import com.github.kr328.kaidl.BinderInterface

@BinderInterface
interface IClashManager {
    fun queryTunnelState(): TunnelState
    fun queryTrafficTotal(): Long
    fun queryProxyGroupNames(excludeNotSelectable: Boolean): List<String>
    fun queryProxyGroup(name: String, proxySort: ProxySort): ProxyGroup
    fun queryConfiguration(): UiConfiguration
    fun queryProviders(): ProviderList

    fun patchSelector(group: String, name: String): Boolean

    fun queryConnections(): ConnectionList
    fun closeConnection(id: String): Boolean
    fun closeConnectionsByHost(host: String, destinationIP: String): Int

    // Exit-IP lookup through one named proxy; blocking in the
    // kernel (parallel sources, 8s each), never switches nodes.
    fun queryExitGeo(name: String): ExitGeo

    // Real download speed test: one at a time, poll for progress,
    // cancel stops immediately. See SpeedTestState error codes.
    fun startSpeedTest(name: String, url: String, durationSec: Int): Boolean
    fun querySpeedTest(): SpeedTestState
    fun cancelSpeedTest(): Boolean

    suspend fun healthCheck(group: String, url: String, timeoutMs: Int)
    suspend fun healthCheckProxy(name: String, url: String, timeoutMs: Int)
    suspend fun updateProvider(type: Provider.Type, name: String)

    fun queryOverride(slot: Clash.OverrideSlot): ConfigurationOverride
    fun patchOverride(slot: Clash.OverrideSlot, configuration: ConfigurationOverride)
    fun clearOverride(slot: Clash.OverrideSlot)

    fun setLogObserver(observer: ILogObserver?)
}