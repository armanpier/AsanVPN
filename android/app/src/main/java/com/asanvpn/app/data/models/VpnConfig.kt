package com.asanvpn.app.data.models

import com.google.gson.annotations.SerializedName

data class ConnectRequest(
    @SerializedName("pin") val pin: String,
    @SerializedName("device_id") val deviceId: String
)

data class WarpConfig(
    @SerializedName("secretKey") val secretKey: String,
    @SerializedName("publicKey") val publicKey: String,
    @SerializedName("address") val address: String = "172.16.0.2/32",
    @SerializedName("endpoint") val endpoint: String = "162.159.192.1:2408",
    @SerializedName("mtu") val mtu: Int = 1280
)

data class TelemetryConfig(
    @SerializedName("enabled") val enabled: Boolean = true,
    @SerializedName("sample_percent") val samplePercent: Int = 25,
    @SerializedName("min_interval_sec") val minIntervalSec: Int = 1800
)

data class ConnectResponse(
    @SerializedName("status") val status: String,
    @SerializedName("message_fa") val messageFa: String?,
    @SerializedName("support_phone") val supportPhone: String?,
    @SerializedName("support_telegram") val supportTelegram: String?,
    @SerializedName("retry_after_seconds") val retryAfterSeconds: Long? = null,
    @SerializedName("locked_until_timestamp") val lockedUntilTimestamp: Long? = null,
    @SerializedName("user_info") val userInfo: UserInfo?,
    @SerializedName("nodes") val nodes: List<VpnNode>?,
    @SerializedName("xray_config") val xrayConfig: Any?,
    @SerializedName("singbox_config") val singboxConfig: Any?,
    @SerializedName("warp_config") val warpConfig: WarpConfig? = null,
    @SerializedName("gemini_guard_nodes") val geminiGuardNodes: List<VpnNode>? = null,
    @SerializedName("telemetry") val telemetry: TelemetryConfig? = null,
    @SerializedName("panels_version") val panelsVersion: Long? = null,
    @SerializedName("server_time") val serverTime: Long? = null
)

data class UserInfo(
    @SerializedName("name") val name: String?,
    @SerializedName("days_left") val daysLeft: Int?,
    @SerializedName("traffic_remaining_bytes") val trafficRemainingBytes: Long? = null,
    @SerializedName("traffic_total_bytes") val trafficTotalBytes: Long? = null,
    @SerializedName("max_devices") val maxDevices: Int? = null,
    @SerializedName("active_devices_count") val activeDevicesCount: Int? = null,
    @SerializedName("subscription_tier") val subscriptionTier: String? = "normal",
    @SerializedName("support_phone") val supportPhone: String?,
    @SerializedName("support_telegram") val supportTelegram: String?,
    @SerializedName("is_admin") val isAdmin: Boolean? = false
)

data class VpnNode @JvmOverloads constructor(
    @SerializedName("protocol") val protocol: String,
    @SerializedName("remark") val remark: String,
    @SerializedName("server") val server: String,
    @SerializedName("port") val port: Int,
    @SerializedName("uuid") val uuid: String? = null,
    @SerializedName("password") val password: String? = null,
    @SerializedName("type") val type: String? = null,
    @SerializedName("security") val security: String? = null,
    @SerializedName("sni") val sni: String? = null,
    @SerializedName("path") val path: String? = null,
    @SerializedName("flow") val flow: String? = null,
    @SerializedName("pbk") val pbk: String? = null,
    @SerializedName("sid") val sid: String? = null,
    @SerializedName("spx") val spx: String? = null,
    @SerializedName("fingerprint") val fingerprint: String? = null,
    @SerializedName("hostHeader") val hostHeader: String? = null,
    @SerializedName("serviceName") val serviceName: String? = null,
    @SerializedName("alpn") val alpn: List<String>? = null,
    @SerializedName("cipher") val cipher: String? = null,
    @SerializedName("encryption") val encryption: String? = null,
    @SerializedName("mode") val mode: String? = null,
    @SerializedName("headerType") val headerType: String? = null,
    @SerializedName("raw_link") val rawLink: String? = null,
    @SerializedName("latency") var latencyMs: Long = 0L,
    @SerializedName("panel_id") val panelId: String? = null,
    @SerializedName("panel_name") val panelName: String? = null,
    @SerializedName("panel_priority") val panelPriority: Int? = 1,
    @SerializedName("download_speed") var downloadSpeedMBs: Double? = null,
    @SerializedName("upload_speed") var uploadSpeedMBs: Double? = null,
    @SerializedName("extra") val extra: String? = null
) {
    constructor(
        protocol: String,
        remark: String,
        server: String,
        port: Int,
        uuid: String?,
        password: String?,
        type: String?,
        security: String?,
        sni: String?,
        path: String?,
        flow: String?,
        pbk: String?,
        sid: String?,
        spx: String?,
        fingerprint: String?,
        hostHeader: String?,
        serviceName: String?,
        alpn: List<String>?,
        cipher: String?,
        latencyMs: Long = 0L,
        panelId: String?,
        panelName: String?,
        panelPriority: Int?
    ) : this(
        protocol, remark, server, port, uuid, password, type, security, sni, path, flow, pbk, sid, spx,
        fingerprint, hostHeader, serviceName, alpn, cipher, null, null, null, null, latencyMs,
        panelId, panelName, panelPriority, null, null, null
    )
}

fun cleanNodeRemark(remark: String?): String {
    if (remark.isNullOrBlank()) return ""
    val clean = remark.split("|")[0].trim()
    return when {
        clean.startsWith("index-") || clean == "index" -> "index"
        clean.startsWith("Tunnel-8443-") || clean == "Tunnel-8443" -> "Tunnel-8443"
        clean.startsWith("Hysteria-Tunnel-") || clean == "Hysteria-Tunnel" -> "Hysteria-Tunnel"
        else -> clean
    }
}

val VpnNode.cleanRemark: String
    get() = cleanNodeRemark(remark)

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECOVERING
}
