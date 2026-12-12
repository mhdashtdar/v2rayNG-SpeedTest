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
    private const val LIMIT = 5_000_000
    suspend fun measure(context: Context, guid: String, active: () -> Boolean): Long = lock.withLock {
        if (!active()) return@withLock -1L
        try {
            val profile = MmkvManager.decodeServerConfig(guid) ?: return@withLock -1L
            // Arbitrary custom routing and policy groups require a dedicated probe builder.
            if (profile.configType in setOf(EConfigType.CUSTOM, EConfigType.POLICYGROUP)) return@withLock -1L
            val result = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
            if (!result.status) return@withLock -1L
            val config = JsonUtil.parseString(result.content) ?: return@withLock -1L
            val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            val outbound = config.getAsJsonArray("outbounds")?.firstOrNull()?.asJsonObject ?: return@withLock -1L
            val tag = outbound.get("tag")?.asString ?: return@withLock -1L
            if (outbound.get("protocol")?.asString in listOf("freedom", "blackhole", "dns")) return@withLock -1L
            config.add("inbounds", JsonArray().apply { add(JsonObject().apply {
                addProperty("listen", "127.0.0.1")
                addProperty("port", port)
                addProperty("protocol", "http")
                addProperty("tag", "download-probe")
                add("settings", JsonObject())
            }) })
            config.add("routing", JsonObject().apply {
                add("rules", JsonArray().apply { add(JsonObject().apply {
                    addProperty("type", "field")
                    add("inboundTag", JsonArray().apply { add("download-probe") })
                    addProperty("outboundTag", tag)
                }) })
            })
            val core = CoreNativeManager.newCoreController(object : CoreCallbackHandler {
                override fun startup() = 0L
                override fun shutdown() = 0L
                override fun onEmitStatus(l: Long, s: String?) = 0L
            })
            try {
                core.startLoop(config.toString(), 0)
                if (!core.isRunning || !active()) return@withLock -1L
                val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
                val connection = URL("https://speed.cloudflare.com/__down?bytes=$LIMIT").openConnection(proxy) as HttpsURLConnection
                try {
                    connection.connectTimeout = 5000
                    connection.readTimeout = 1000
                    connection.instanceFollowRedirects = false
                    connection.useCaches = false
                    connection.setRequestProperty("Accept-Encoding", "identity")
                    if (connection.responseCode != 200) return@withLock -1L
                    val start = SystemClock.elapsedRealtime()
                    var bytes = 0L
                    connection.inputStream.use { input ->
                        val buffer = ByteArray(16384)
                        while (active() && bytes < LIMIT && SystemClock.elapsedRealtime() - start < 5000) {
                            val count = try { input.read(buffer, 0, minOf(buffer.size.toLong(), LIMIT - bytes).toInt()) }
                            catch (_: SocketTimeoutException) { break }
                            if (count < 0) break
                            bytes += count
                        }
                    }
                    if (!active() || bytes == 0L) -1L else bytes * 8 / (SystemClock.elapsedRealtime() - start).coerceAtLeast(1)
                } finally { connection.disconnect() }
            } finally { core.stopLoop() }
        } catch (_: Exception) { -1L }
    }
}
