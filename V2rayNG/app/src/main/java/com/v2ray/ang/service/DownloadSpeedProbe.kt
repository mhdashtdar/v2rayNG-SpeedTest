package com.v2ray.ang.service

import android.content.Context
import android.os.SystemClock
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.core.CoreNativeManager
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.JsonUtil
import libv2ray.CoreCallbackHandler
import java.net.*
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Returns kilobits/sec, or -1 on failure. Never falls back to a direct HTTP request. */
internal object DownloadSpeedProbe {
    private val lock = Mutex()
    private const val DEFAULT_URL = "https://speed.cloudflare.com/__down?bytes={bytes}"
    suspend fun measure(context: Context, guid: String, progress: (Int) -> Unit = {}, active: () -> Boolean): Long = lock.withLock {
        if (!active()) return@withLock -1L
        try {
            val LIMIT = (MmkvManager.decodeSettingsString("speed_test_mb")?.toIntOrNull() ?: 5).coerceIn(1, 100) * 1_000_000
            val profile = MmkvManager.decodeServerConfig(guid) ?: return@withLock -1L
            // Policy groups still require a dedicated probe builder.
            if (profile.configType == EConfigType.POLICYGROUP) return@withLock -1L
            val result = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
            if (!result.status) return@withLock -1L
            val config = JsonUtil.parseString(result.content) ?: return@withLock -1L
            val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            val outbounds = config.getAsJsonArray("outbounds") ?: return@withLock -1L
            val proxyProtocols = setOf("vless", "vmess", "trojan", "shadowsocks", "socks", "http", "wireguard", "hysteria", "hysteria2")
            val candidates = outbounds.filter { it.isJsonObject }.map { it.asJsonObject }
                .filter { it.get("protocol")?.asString in proxyProtocols }
            // Prefer the conventional proxy tag; never guess among multiple unnamed proxies.
            val outbound = if (profile.configType == EConfigType.CUSTOM) {
                candidates.singleOrNull { it.get("tag")?.asString == "proxy" }
                    ?: candidates.singleOrNull() ?: return@withLock -1L
            } else {
                outbounds.firstOrNull()?.asJsonObject ?: return@withLock -1L
            }
            if (outbound.get("protocol")?.asString !in proxyProtocols) return@withLock -1L
            val tag = outbound.get("tag")?.asString?.takeIf { it.isNotBlank() }
                ?: "download-probe-out-${java.util.UUID.randomUUID()}".also { outbound.addProperty("tag", it) }
            if (outbounds.count { it.isJsonObject && it.asJsonObject.get("tag")?.asString == tag } != 1) return@withLock -1L
            val inboundTag = "download-probe-${java.util.UUID.randomUUID()}"
            // Do not start the user's original listeners or API services.
            config.remove("api")
            config.remove("metrics")
            config.remove("reverse")
            config.add("inbounds", JsonArray().apply { add(JsonObject().apply {
                addProperty("listen", "127.0.0.1")
                addProperty("port", port)
                addProperty("protocol", "http")
                addProperty("tag", inboundTag)
                add("settings", JsonObject())
            }) })
            val routing = config.get("routing")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
            val previousRules = routing.get("rules")?.takeIf { it.isJsonArray }?.asJsonArray
            routing.add("rules", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("type", "field")
                    add("inboundTag", JsonArray().apply { add(inboundTag) })
                    addProperty("outboundTag", tag)
                })
                previousRules?.forEach { add(it) }
            })
            config.add("routing", routing)
            val core = CoreNativeManager.newCoreController(object : CoreCallbackHandler {
                override fun startup() = 0L
                override fun shutdown() = 0L
                override fun onEmitStatus(l: Long, s: String?) = 0L
            })
            try {
                core.startLoop(config.toString(), 0)
                if (!core.isRunning || !active()) return@withLock -1L
                val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
                val connection = URL((MmkvManager.decodeSettingsString("speed_test_url")?.takeIf { it.isNotBlank() } ?: DEFAULT_URL).replace("{bytes}", LIMIT.toString())).openConnection(proxy) as HttpsURLConnection
                try {
                    connection.connectTimeout = 15000
                    connection.readTimeout = 5000
                    connection.instanceFollowRedirects = false
                    connection.useCaches = false
                    connection.setRequestProperty("Accept-Encoding", "identity")
                    if (connection.responseCode != 200) return@withLock -1L
                    val start = SystemClock.elapsedRealtime()
                    var bytes = 0L
                    connection.inputStream.use { input ->
                        val buffer = ByteArray(16384)
                        while (active() && bytes < LIMIT && SystemClock.elapsedRealtime() - start < 30000) {
                            val count = try { input.read(buffer, 0, minOf(buffer.size.toLong(), LIMIT - bytes).toInt()) }
                            catch (_: SocketTimeoutException) { break }
                            if (count < 0) break
                            bytes += count
                            progress((bytes * 100 / LIMIT).toInt().coerceIn(0, 100))
                        }
                    }
                    if (!active() || bytes == 0L) -1L else bytes * 8 / (SystemClock.elapsedRealtime() - start).coerceAtLeast(1)
                } finally { connection.disconnect() }
            } finally { core.stopLoop() }
        } catch (_: Exception) { -1L }
    }
}
