package com.v2ray.ang.service

import android.content.Context
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.core.CoreNativeManager
import com.v2ray.ang.dto.RealPingEvent
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.isComplexType
import com.v2ray.ang.extension.isNotNullEmpty
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SpeedtestManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

internal object RealPingExecutionLimiter {
    private val customConfigMutex = Mutex()

    suspend fun <T> run(configType: EConfigType, block: () -> T): T {
        // Custom profiles bypass speed-test trimming and start complete Xray configs.
        // Parallel teardown can abort the native probe process, so serialize their
        // JNI measurements globally across batches.
        return if (configType == EConfigType.CUSTOM) {
            customConfigMutex.withLock { block() }
        } else {
            block()
        }
    }
}

/**
 * Worker that runs a batch of real-ping tests independently.
 * Each batch owns its own CoroutineScope/dispatcher and can be cancelled separately.
 */
class RealPingWorkerService(
    private val context: Context,
    private val guids: List<String>,
    private val onlyTcp: Boolean = false,
    private val downloadSpeed: Boolean = false,
    private val autoDownload: Boolean = false,
    private val onEvent: (RealPingEvent) -> Unit = {}
) {
    private val job = SupervisorJob()
    private val concurrency = SettingsManager.getRealPingConcurrency()
    private val dispatcher = Executors.newFixedThreadPool(if (downloadSpeed) 1 else if (onlyTcp) concurrency * 2 else concurrency).asCoroutineDispatcher()
    private val scope = CoroutineScope(job + dispatcher + CoroutineName("RealPingBatchWorker"))

    private val runningCount = AtomicInteger(0)
    private val totalCount = AtomicInteger(0)

    fun start() {
        val jobs = guids.map { guid ->
            totalCount.incrementAndGet()
            scope.launch {
                runningCount.incrementAndGet()
                try {
                    val result = if (downloadSpeed) {
                        fun stage(name: String, percent: Int = 0) {
                            if (scope.isActive) onEvent(RealPingEvent.Progress("probe|$guid|$name|$percent"))
                        }
                        val tcpOk = if (autoDownload) { stage("TCP"); startTcping(guid) >= 0 } else true
                        val delayOk = if (autoDownload && tcpOk && scope.isActive) { stage("Real Delay"); startRealPing(guid) >= 0 } else !autoDownload
                        if (!tcpOk || !delayOk || !scope.isActive) -1L else {
                            stage("Download")
                            var last = -1
                            val retries = (com.v2ray.ang.handler.MmkvManager.decodeSettingsString("speed_test_retries")?.toIntOrNull() ?: 0).coerceIn(0, 2)
                            var measured = -1L
                            for (attempt in 0..retries) {
                                if (!scope.isActive) break
                                last = -1
                                stage("Download", 0)
                                measured = DownloadSpeedProbe.measure(context, guid, progress = { percent ->
                                    if (percent != last) { last = percent; stage("Download", percent) }
                                }) { scope.isActive }
                                if (measured > 0) break
                            }
                            measured
                        }
                    } else if (onlyTcp) startTcping(guid) else startRealPing(guid)
                    if (scope.isActive) {
                        onEvent(RealPingEvent.Result(guid, result))
                    }
                } catch (_: Throwable) {
                    // ignore
                } finally {
                    val count = totalCount.decrementAndGet()
                    val left = runningCount.decrementAndGet()
                    if (scope.isActive) {
                        onEvent(RealPingEvent.Progress("$left / $count"))
                    }
                }
            }
        }

        scope.launch {
            try {
                joinAll(*jobs.toTypedArray())
                if (isActive) {
                    onEvent(RealPingEvent.Finish("0"))
                }
            } catch (_: CancellationException) {
                // If cancelled, don't send finish event to avoid confusion
            } finally {
                close()
            }
        }
    }

    fun cancel() {
        job.cancel()
    }

    private fun close() {
        try {
            dispatcher.close()
        } catch (_: Throwable) {
            // ignore
        }
    }

    private suspend fun startRealPing(guid: String): Long {
        val retFailure = -1L

        val config = MmkvManager.decodeServerConfig(guid) ?: return retFailure
        if (!config.configType.isComplexType()
            && config.configType != EConfigType.HYSTERIA2
            && config.configType != EConfigType.WIREGUARD
            && config.alpn?.startsWith("h3") != true
            && config.server.isNotNullEmpty()
            && config.serverPort?.toIntOrNull() != null
        ) {
            val url = config.server.orEmpty()
            val port = config.serverPort.orEmpty().toInt()
            val tcpTime = SpeedtestManager.socketConnectTime(url, port, 1000)
            if (tcpTime <= -1L) {
                return retFailure
            }
        }

        val configResult = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
        if (!configResult.status) {
            return retFailure
        }
        return RealPingExecutionLimiter.run(config.configType) {
            CoreNativeManager.measureOutboundDelay(configResult.content, SettingsManager.getDelayTestUrl())
        }
    }

    private fun startTcping(guid: String): Long {
        val retFailure = -1L

        val config = MmkvManager.decodeServerConfig(guid) ?: return retFailure
        if (!config.configType.isComplexType()
            && config.configType != EConfigType.HYSTERIA2
            && config.configType != EConfigType.WIREGUARD
            && config.alpn?.split(',')?.all { it.trim().startsWith("h3") } != true
            && config.server.isNotNullEmpty()
            && config.serverPort?.toIntOrNull() != null
        ) {
            val url = config.server.orEmpty()
            val port = config.serverPort.orEmpty().toInt()
            val tcpTime = SpeedtestManager.socketConnectTime(url, port, 1000)

            return tcpTime
        }

        if (config.configType == EConfigType.CUSTOM) {
            return try {
                val raw = MmkvManager.decodeServerRaw(guid) ?: return retFailure
                val out = com.google.gson.JsonParser.parseString(raw).asJsonObject.getAsJsonArray("outbounds")
                val candidates = out.map { it.asJsonObject }.filter { it.get("protocol")?.asString in setOf("vless", "vmess", "trojan", "shadowsocks", "socks", "http") }
                val chosen = candidates.singleOrNull { it.get("tag")?.asString == "proxy" } ?: candidates.singleOrNull() ?: return retFailure
                val settings = chosen.getAsJsonObject("settings")
                val endpoints = settings.getAsJsonArray("vnext") ?: settings.getAsJsonArray("servers") ?: return retFailure
                val endpoint = endpoints.singleOrNull()?.asJsonObject ?: return retFailure
                SpeedtestManager.socketConnectTime(endpoint.get("address").asString, endpoint.get("port").asInt, 5000)
            } catch (_: Exception) { retFailure }
        }
        return retFailure
    }
}
