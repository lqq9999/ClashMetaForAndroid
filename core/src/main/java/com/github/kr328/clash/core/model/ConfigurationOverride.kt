package com.github.kr328.clash.core.model

import android.os.Parcel
import android.os.Parcelable
import com.github.kr328.clash.core.util.Parcelizer
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

// JsonObject's built-in serializer only works with a JsonEncoder,
// but ConfigurationOverride also crosses processes through
// Parcelizer (queryOverride/patchOverride AIDL), whose encoder is
// not a JsonEncoder -- adding the first extra node then failed
// with "This serializer can be used only with Json format".
// This serializer writes the raw object in JSON (override.json
// format unchanged, Go side untouched) and the JSON text form in
// a Parcel.
object JsonObjectParcelSerializer : KSerializer<JsonObject> {
    override val descriptor: SerialDescriptor =
        JsonObject.serializer().descriptor

    override fun serialize(encoder: Encoder, value: JsonObject) {
        if (encoder is JsonEncoder) {
            JsonObject.serializer().serialize(encoder, value)
        } else {
            encoder.encodeString(value.toString())
        }
    }

    override fun deserialize(decoder: Decoder): JsonObject {
        return if (decoder is JsonDecoder) {
            JsonObject.serializer().deserialize(decoder)
        } else {
            Json.parseToJsonElement(decoder.decodeString()).jsonObject
        }
    }
}

@Serializable
data class ConfigurationOverride(
    @SerialName("port")
    var httpPort: Int? = null,

    @SerialName("socks-port")
    var socksPort: Int? = null,

    @SerialName("redir-port")
    var redirectPort: Int? = null,

    @SerialName("tproxy-port")
    var tproxyPort: Int? = null,

    @SerialName("mixed-port")
    var mixedPort: Int? = null,

    @SerialName("authentication")
    var authentication: List<String>? = null,

    @SerialName("allow-lan")
    var allowLan: Boolean? = null,

    @SerialName("bind-address")
    var bindAddress: String? = null,

    @SerialName("mode")
    var mode: TunnelState.Mode? = null,

    @SerialName("log-level")
    var logLevel: LogMessage.Level? = null,

    @SerialName("ipv6")
    var ipv6: Boolean? = null,

    @SerialName("external-controller")
    var externalController: String? = null,

    @SerialName("external-controller-tls")
    var externalControllerTLS: String? = null,

    @SerialName("external-controller-cors")
    var externalControllerCors: ExternalControllerCors = ExternalControllerCors(),

    @SerialName("secret")
    var secret: String? = null,

    @SerialName("hosts")
    var hosts: Map<String, String>? = null,

    @SerialName("unified-delay")
    var unifiedDelay: Boolean? = null,

    @SerialName("geodata-mode")
    var geodataMode: Boolean? = null,

    @SerialName("tcp-concurrent")
    var tcpConcurrent: Boolean? = null,

    @SerialName("find-process-mode")
    var findProcessMode: FindProcessMode? = null,

    @SerialName("dns")
    val dns: Dns = Dns(),

    @SerialName("clash-for-android")
    val app: App = App(),

    @SerialName("sniffer")
    val sniffer: Sniffer = Sniffer(),

    @SerialName("geox-url")
    val geoxurl: GeoXUrl = GeoXUrl(),
) : Parcelable {
    @Serializable
    data class Dns(
        @SerialName("enable")
        var enable: Boolean? = null,

        @SerialName("prefer-h3")
        var preferH3: Boolean? = null,

        @SerialName("listen")
        var listen: String? = null,

        @SerialName("ipv6")
        var ipv6: Boolean? = null,

        @SerialName("use-hosts")
        var useHosts: Boolean? = null,

        @SerialName("enhanced-mode")
        var enhancedMode: DnsEnhancedMode? = null,

        @SerialName("nameserver")
        var nameServer: List<String>? = null,

        @SerialName("fallback")
        var fallback: List<String>? = null,

        @SerialName("default-nameserver")
        var defaultServer: List<String>? = null,

        @SerialName("fake-ip-filter")
        var fakeIpFilter: List<String>? = null,

        @SerialName("fake-ip-filter-mode")
        var fakeIPFilterMode: FilterMode? = null,

        @SerialName("fallback-filter")
        val fallbackFilter: DnsFallbackFilter = DnsFallbackFilter(),

        @SerialName("nameserver-policy")
        var nameserverPolicy: Map<String, String>? = null,
    )

    @Serializable
    data class DnsFallbackFilter(
        @SerialName("geoip")
        var geoIp: Boolean? = null,

        @SerialName("geoip-code")
        var geoIpCode: String? = null,

        @SerialName("ipcidr")
        var ipcidr: List<String>? = null,

        @SerialName("domain")
        var domain: List<String>? = null,
    )

    @Serializable
    data class App(
        @SerialName("append-system-dns")
        var appendSystemDns: Boolean? = null,

        // Manual routing rules created from the live-connections
        // page. Stored in the persist override so they survive
        // restarts and profile switches; the Go config processor
        // prepends them to the profile rules on every load.
        @SerialName("manual-rules")
        var manualRules: List<String>? = null,

        // Chain proxy: proxy name -> front group or single proxy name, set by
        // long-pressing a proxy card. The Go config processor
        // injects dialer-proxy for these on every load (including
        // provider proxies via override-expr), skipping entries
        // whose proxy/group is absent from the current profile.
        @SerialName("dialer-proxies")
        var dialerProxies: Map<String, String>? = null,

        // Built-in Tailscale outbound settings (Settings ->
        // Tailscale). The auth key is a credential: WebDAV backup
        // strips it from the backup zip and restores the local
        // value, like the WebDAV password.
        @SerialName("tailscale")
        var tailscale: Tailscale? = null,

        // Manually pinned proxies of url-test / fallback groups:
        // group name -> pinned proxy name. The kernel fixed state
        // is in-memory only, so the proxy page replays these with
        // patchSelector after a restart / config reload / profile
        // switch. Combined-selection auto-pins are NOT stored here
        // (they live in UiStore and are re-evaluated); entries
        // whose group or proxy is absent from the current profile
        // are skipped on replay.
        @SerialName("pinned-proxies")
        var pinnedProxies: Map<String, String>? = null,

        // Locally stored extra nodes (added by share link or a
        // pure-node subscription) that can be injected into any
        // profile. Null in override files written before this
        // feature existed. The Go config processor injects the
        // nodes selected for the current profile on every load;
        // see patchExtraNodes in process.go.
        @SerialName("extra-nodes")
        var extraNodes: ExtraNodes? = null
    )

    // Extra-node store. Node entries are full mihomo proxy
    // objects (name/type/server/port/...), kept as raw JSON so
    // every protocol field round-trips untouched.
    @Serializable
    data class ExtraNodes(
        // Nodes added one by one (share links / pasted text).
        @SerialName("local")
        var local: List<@Serializable(with = JsonObjectParcelSerializer::class) JsonObject> = emptyList(),

        // Pure-node subscriptions: the nodes fetched from url,
        // refreshed by the UI layer.
        @SerialName("subscriptions")
        var subscriptions: List<ExtraSubscription> = emptyList(),

        // Which extra nodes join which profile:
        // profile UUID -> node keys, where a key is
        // "local|<node name>" or "sub|<subscription name>|<node name>".
        @SerialName("include")
        var include: Map<String, List<String>> = emptyMap(),

        // Where the injected "额外节点" group sits per profile:
        // profile UUID -> "first" / "last" / "after:<group name>".
        // Missing entry means "last".
        @SerialName("position")
        var position: Map<String, String> = emptyMap()
    )

    @Serializable
    data class ExtraSubscription(
        @SerialName("name")
        var name: String = "",

        @SerialName("url")
        var url: String = "",

        @SerialName("nodes")
        var nodes: List<@Serializable(with = JsonObjectParcelSerializer::class) JsonObject> = emptyList()
    )

    @Serializable
    data class Tailscale(
        @SerialName("enable")
        var enable: Boolean? = null,

        @SerialName("hostname")
        var hostname: String? = null,

        @SerialName("auth-key")
        var authKey: String? = null,

        @SerialName("exit-node")
        var exitNode: String? = null,

        // Accept subnet routes advertised by other tailnet
        // devices. Null (older files) means true, matching the
        // behaviour before this switch existed.
        @SerialName("accept-routes")
        var acceptRoutes: Boolean? = null
    )

    @Serializable
    enum class FindProcessMode {
        @SerialName("off")
        Off,

        @SerialName("strict")
        Strict,

        @SerialName("always")
        Always,
    }
    @Serializable
    enum class DnsEnhancedMode {
        @SerialName("normal")
        None,

        @SerialName("redir-host")
        Mapping,

        @SerialName("fake-ip")
        FakeIp,
    }
    @Serializable
    enum class FilterMode {
        @SerialName("blacklist")
        BlackList,

        @SerialName("whitelist")
        WhiteList,

        @SerialName("rule")
        Rule,
    }

    @Serializable
    data class Sniffer(
        @SerialName("enable")
        var enable: Boolean? = null,

        @SerialName("sniff")
        var sniff: Sniff = Sniff(),

        @SerialName("force-dns-mapping")
        var forceDnsMapping: Boolean? = null,

        @SerialName("parse-pure-ip")
        var parsePureIp: Boolean? = null,

        @SerialName("override-destination")
        var overrideDestination: Boolean? = null,

        @SerialName("force-domain")
        var forceDomain: List<String>? = null,

        @SerialName("skip-domain")
        var skipDomain: List<String>? = null,

        @SerialName("skip-src-address")
        var skipSrcAddress: List<String>? = null,

        @SerialName("skip-dst-address")
        var skipDstAddress: List<String>? = null,
    )

    @Serializable
    data class GeoXUrl(
        @SerialName("geoip")
        var geoip: String? = null,

        @SerialName("mmdb")
        var mmdb: String? = null,

        @SerialName("geosite")
        var geosite: String? = null,
    )

    @Serializable
    data class ExternalControllerCors(
        @SerialName("allow-origins")
        var allowOrigins: List<String>? = null,

        @SerialName("allow-private-network")
        var allowPrivateNetwork: Boolean? = null,
    )

    @Serializable
    data class Sniff(
        @SerialName("HTTP")
        var http: ProtocolConig = ProtocolConig(),

        @SerialName("TLS")
        var tls: ProtocolConig = ProtocolConig(),

        @SerialName("QUIC")
        var quic: ProtocolConig = ProtocolConig(),
    )

    @Serializable
    data class ProtocolConig(
        @SerialName("ports")
        var ports: List<String>? = null,

        @SerialName("override-destination")
        var overrideDestination: Boolean? = null,
    )

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        Parcelizer.encodeToParcel(serializer(), parcel, this)
    }

    override fun describeContents(): Int {
        return 0
    }

    companion object CREATOR : Parcelable.Creator<ConfigurationOverride> {
        override fun createFromParcel(parcel: Parcel): ConfigurationOverride {
            return Parcelizer.decodeFromParcel(serializer(), parcel)
        }

        override fun newArray(size: Int): Array<ConfigurationOverride?> {
            return arrayOfNulls(size)
        }
    }
}