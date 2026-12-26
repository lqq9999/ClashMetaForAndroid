package com.github.kr328.clash.service

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.*
import com.github.kr328.clash.service.data.Selection
import com.github.kr328.clash.service.data.SelectionDao
import com.github.kr328.clash.service.remote.IClashManager
import com.github.kr328.clash.service.remote.ILogObserver
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.sendOverrideChanged
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ReceiveChannel
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

class ClashManager(private val context: Context) : IClashManager,
    CoroutineScope by CoroutineScope(Dispatchers.IO) {
    private val store = ServiceStore(context)
    private var logReceiver: ReceiveChannel<LogMessage>? = null

    // Owning-app resolution caches for the connections page: the
    // page polls every second, so owner lookups are cached by
    // connection tuple and uid -> (package, label).
    private val ownerUidCache = ConcurrentHashMap<String, Int>()
    private val appInfoCache = ConcurrentHashMap<Int, Pair<String, String>>()

    override fun queryTunnelState(): TunnelState {
        return Clash.queryTunnelState()
    }

    override fun queryTrafficTotal(): Long {
        return Clash.queryTrafficTotal()
    }

    override fun queryProxyGroupNames(excludeNotSelectable: Boolean): List<String> {
        return Clash.queryGroupNames(excludeNotSelectable)
    }

    override fun queryProxyGroup(name: String, proxySort: ProxySort): ProxyGroup {
        return Clash.queryGroup(name, proxySort)
    }

    override fun queryConfiguration(): UiConfiguration {
        return Clash.queryConfiguration()
    }

    override fun queryProviders(): ProviderList {
        return ProviderList(Clash.queryProviders())
    }

    override fun queryOverride(slot: Clash.OverrideSlot): ConfigurationOverride {
        return Clash.queryOverride(slot)
    }

    override fun patchSelector(group: String, name: String): Boolean {
        return Clash.patchSelector(group, name).also {
            val current = store.activeProfile ?: return@also

            if (it) {
                SelectionDao().setSelected(Selection(current, group, name))
            } else {
                SelectionDao().removeSelected(current, group)
            }
        }
    }

    override fun queryConnections(): ConnectionList {
        val connections = Clash.queryConnections()

        connections.forEach { resolveApp(it) }

        return ConnectionList(connections)
    }

    override fun closeConnection(id: String): Boolean {
        return Clash.closeConnection(id)
    }

    override fun closeConnectionsByHost(host: String, destinationIP: String): Int {
        return Clash.closeConnectionsByHost(host, destinationIP)
    }

    override fun queryExitGeo(name: String): ExitGeo {
        return Clash.queryExitGeo(name)
    }

    override fun startSpeedTest(name: String, url: String, durationSec: Int): Boolean {
        return Clash.startSpeedTest(name, url, durationSec)
    }

    override fun querySpeedTest(): SpeedTestState {
        return Clash.querySpeedTest()
    }

    override fun cancelSpeedTest(): Boolean {
        return Clash.cancelSpeedTest()
    }

    // Fill appPackage/appLabel from the connection owner. The
    // kernel side resolves uid/package from the raw socket
    // addresses (process carries the package name in CMFA builds);
    // otherwise ask ConnectivityManager who owns the source
    // socket. Any failure leaves the fields empty and the UI
    // shows 未知应用.
    private fun resolveApp(connection: ConnectionInfo) {
        try {
            // Package name straight from the kernel lookup.
            if (connection.process.contains('.')) {
                val pm = context.packageManager
                val label = runCatching {
                    pm.getApplicationInfo(connection.process, 0).loadLabel(pm).toString()
                }.getOrNull()

                if (label != null) {
                    connection.appPackage = connection.process
                    connection.appLabel = label
                    return
                }
            }

            var uid = connection.uid

            if (uid <= 0 && Build.VERSION.SDK_INT >= 29 &&
                connection.destinationIP.isNotEmpty() && connection.destinationIP != "::"
            ) {
                val key = "${connection.network}|${connection.sourceIP}:${connection.sourcePort}" +
                    "|${connection.destinationIP}:${connection.destinationPort}"

                uid = ownerUidCache[key] ?: run {
                    if (ownerUidCache.size > 2000)
                        ownerUidCache.clear()

                    val protocol = if (connection.network == "udp") 17 else 6
                    val source = InetSocketAddress(connection.sourceIP, connection.sourcePort)
                    val target = InetSocketAddress(connection.destinationIP, connection.destinationPort)
                    val connectivity = context.getSystemService<ConnectivityManager>()

                    val resolved = runCatching {
                        connectivity?.getConnectionOwnerUid(protocol, source, target) ?: -1
                    }.getOrElse { -1 }

                    ownerUidCache[key] = resolved
                    resolved
                }
            }

            if (uid <= 0)
                return

            val (packageName, label) = appInfoCache[uid] ?: run {
                val pm = context.packageManager
                val pkg = runCatching { pm.getPackagesForUid(uid)?.firstOrNull() }
                    .getOrNull() ?: ""
                val name = if (pkg.isEmpty()) {
                    ""
                } else {
                    runCatching {
                        pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
                    }.getOrElse { pkg }
                }

                (pkg to name).also { appInfoCache[uid] = it }
            }

            connection.appPackage = packageName
            connection.appLabel = label
        } catch (e: Exception) {
            // Unknown app; never fail the whole list for one row.
        }
    }

    override fun patchOverride(slot: Clash.OverrideSlot, configuration: ConfigurationOverride) {
        Clash.patchOverride(slot, configuration)

        context.sendOverrideChanged()
    }

    override fun clearOverride(slot: Clash.OverrideSlot) {
        Clash.clearOverride(slot)
    }

    override suspend fun healthCheck(group: String, url: String, timeoutMs: Int) {
        return Clash.healthCheck(group, url, timeoutMs).await()
    }

    override suspend fun healthCheckProxy(name: String, url: String, timeoutMs: Int) {
        return Clash.healthCheckProxy(name, url, timeoutMs).await()
    }

    override suspend fun updateProvider(type: Provider.Type, name: String) {
        return Clash.updateProvider(type, name).await()
    }

    override fun setLogObserver(observer: ILogObserver?) {
        synchronized(this) {
            logReceiver?.apply {
                cancel()

                Clash.forceGc()
            }

            if (observer != null) {
                logReceiver = Clash.subscribeLogcat().also { c ->
                    launch {
                        try {
                            while (isActive) {
                                observer.newItem(c.receive())
                            }
                        } catch (e: CancellationException) {
                            // intended behavior
                            // ignore
                        } catch (e: Exception) {
                            Log.w("UI crashed", e)
                        } finally {
                            withContext(NonCancellable) {
                                c.cancel()

                                Clash.forceGc()
                            }
                        }
                    }
                }
            }
        }
    }
}