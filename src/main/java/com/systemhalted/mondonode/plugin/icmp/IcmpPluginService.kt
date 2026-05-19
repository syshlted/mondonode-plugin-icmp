package com.systemhalted.mondonode.plugin.icmp

import com.systemhalted.mondonode.sdk.IDataCallback
import com.systemhalted.mondonode.sdk.MetricData
import com.systemhalted.mondonode.sdk.MonitorDefinition
import com.systemhalted.mondonode.sdk.ParamType
import com.systemhalted.mondonode.sdk.PluginCapability
import com.systemhalted.mondonode.sdk.PluginCapabilityType
import com.systemhalted.mondonode.sdk.PluginManifest
import com.systemhalted.mondonode.sdk.PluginParameterSpec
import com.systemhalted.mondonode.sdk.PluginServiceBase
import com.systemhalted.mondonode.sdk.ValidRange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.InetAddress

class IcmpPluginService : PluginServiceBase() {

    private val scope = CoroutineScope(Dispatchers.IO)
    private var streamJob: Job? = null

    @Volatile private var configuredMonitors: List<MonitorDefinition> = emptyList()

    override fun onGetManifest(): PluginManifest = PluginManifest(
        pluginId = PLUGIN_ID,
        name = "ICMP Monitor",
        version = "1.0.0",
        author = "SystemHalted",
        description = "Ping-based reachability and round-trip latency monitoring.",
        capabilities = listOf(
            PluginCapability(
                type = PluginCapabilityType.NETWORK_MONITOR,
                id = CAPABILITY_ID,
                name = "ICMP Ping",
                description = "Sends ICMP echo requests and reports RTT and packet loss.",
                parameters = listOf(
                    PluginParameterSpec(
                        key = "host",
                        type = ParamType.STRING,
                        shortName = "Host",
                        description = "IP address or hostname to ping.",
                        required = true
                    ),
                    PluginParameterSpec(
                        key = "count",
                        type = ParamType.INT,
                        shortName = "Count",
                        description = "ICMP echo requests per check.",
                        required = false,
                        validRange = ValidRange(min = 1.0, max = 20.0),
                        defaultValue = DEFAULT_COUNT.toString()
                    ),
                    PluginParameterSpec(
                        key = "timeout_seconds",
                        type = ParamType.INT,
                        shortName = "Timeout",
                        description = "Per-check timeout.",
                        required = false,
                        unit = "seconds",
                        validRange = ValidRange(min = 1.0, max = 60.0),
                        defaultValue = DEFAULT_TIMEOUT_SECONDS.toString()
                    )
                )
            )
        ),
        publicKeyBase64 = ""
    )

    // Subscribe path: runs all configured monitors in a polling loop.
    // Primary execution path is onExecute() (alarm-triggered, one monitor at a time).
    override fun onSubscribe(callback: IDataCallback) {
        streamJob?.cancel()
        val monitors = configuredMonitors.filter { it.enabled }
        if (monitors.isEmpty()) {
            callback.onPluginError("ICMP_NO_MONITORS", "No monitors configured; call configure() first.")
            return
        }
        streamJob = scope.launch {
            while (true) {
                monitors.forEach { monitor ->
                    val host = monitor.parameters["host"] ?: return@forEach
                    val count = monitor.parameters["count"]?.toIntOrNull()?.coerceIn(1, 20) ?: DEFAULT_COUNT
                    val timeoutSeconds = monitor.parameters["timeout_seconds"]?.toIntOrNull()?.coerceIn(1, 60) ?: DEFAULT_TIMEOUT_SECONDS
                    val metric = runPing(host, count, timeoutSeconds)
                    runCatching { callback.onMetricReceived(Json.encodeToString(metric)) }
                }
                delay(60_000L)
            }
        }
    }

    override fun onUnsubscribe() {
        streamJob?.cancel()
        streamJob = null
    }

    // configJson is List<MonitorDefinition> serialised by the management app via configurePlugin().
    override fun onConfigure(configJson: String): Boolean {
        return try {
            configuredMonitors = Json.decodeFromString(configJson)
            true
        } catch (_: Exception) {
            false
        }
    }

    // configJson is Map<String, String> serialised by MonitorExecutorService for a single alarm run.
    override fun onExecute(configJson: String, callback: IDataCallback) {
        scope.launch {
            val params = try {
                Json.decodeFromString<Map<String, String>>(configJson)
            } catch (e: Exception) {
                callback.onPluginError("ICMP_BAD_CONFIG", "Invalid config JSON: ${e.message}")
                return@launch
            }
            val host = params["host"]
            if (host.isNullOrBlank()) {
                callback.onPluginError("ICMP_NO_HOST", "Missing required parameter: host")
                return@launch
            }
            val count = params["count"]?.toIntOrNull()?.coerceIn(1, 20) ?: DEFAULT_COUNT
            val timeoutSeconds = params["timeout_seconds"]?.toIntOrNull()?.coerceIn(1, 60) ?: DEFAULT_TIMEOUT_SECONDS
            val metric = runPing(host, count, timeoutSeconds)
            runCatching { callback.onMetricReceived(Json.encodeToString(metric)) }
        }
    }

    private fun runPing(host: String, count: Int, timeoutSeconds: Int): MetricData {
        val timestampMs = System.currentTimeMillis()
        val values = tryExecPing(host, count, timeoutSeconds)
            ?: fallbackIsReachable(host, count, timeoutSeconds)
        return MetricData(
            pluginId = PLUGIN_ID,
            capabilityId = CAPABILITY_ID,
            timestampMs = timestampMs,
            values = values
        )
    }

    private fun tryExecPing(host: String, count: Int, timeoutSeconds: Int): Map<String, String>? {
        return try {
            // -c: packet count, -w: overall deadline, -W: per-probe timeout (Android toybox ping)
            val deadline = (count * timeoutSeconds).coerceAtLeast(timeoutSeconds + 1)
            val process = Runtime.getRuntime().exec(
                arrayOf("ping", "-c", count.toString(), "-w", deadline.toString(), "-W", timeoutSeconds.toString(), host)
            )
            val output = process.inputStream.bufferedReader().readText()
            process.errorStream.bufferedReader().readText() // drain stderr to avoid blocking
            process.waitFor()
            parsePingOutput(host, output, count)
        } catch (_: Exception) {
            null
        }
    }

    private fun parsePingOutput(host: String, output: String, sentCount: Int): Map<String, String>? {
        if (output.isBlank()) return null

        // "PING 8.8.8.8 (8.8.8.8): 56 data bytes" or "PING google.com (142.250.x.x): ..."
        val resolvedIp = Regex("""PING \S+ \(([^)]+)\)""").find(output)?.groupValues?.getOrNull(1)

        // "3 packets transmitted, 3 received, 0% packet loss"
        val statsMatch = Regex("""(\d+) packets transmitted, (\d+) received, ([\d.]+)% packet loss""")
            .find(output) ?: return null

        val sent = statsMatch.groupValues[1].toIntOrNull() ?: sentCount
        val received = statsMatch.groupValues[2].toIntOrNull() ?: 0
        val lossPercent = statsMatch.groupValues[3].toFloatOrNull() ?: 100.0f
        val reachable = received > 0

        val values = mutableMapOf(
            "host" to host,
            "sent" to sent.toString(),
            "received" to received.toString(),
            "loss_percent" to lossPercent.toString(),
            "reachable" to reachable.toString(),
            "method" to "ping"
        )
        if (resolvedIp != null && resolvedIp != host) values["resolved_ip"] = resolvedIp

        if (reachable) {
            // Android toybox: "round-trip min/avg/max = 11.8/12.1/12.3 ms"
            val toybox = Regex("""round-trip min/avg/max = ([\d.]+)/([\d.]+)/([\d.]+) ms""").find(output)
            // Linux: "rtt min/avg/max/mdev = 11.8/12.1/12.3/0.2 ms"
            val linux = Regex("""rtt min/avg/max/mdev = ([\d.]+)/([\d.]+)/([\d.]+)/([\d.]+) ms""").find(output)
            when {
                toybox != null -> {
                    values["min_rtt_ms"] = toybox.groupValues[1]
                    values["avg_rtt_ms"] = toybox.groupValues[2]
                    values["max_rtt_ms"] = toybox.groupValues[3]
                }
                linux != null -> {
                    values["min_rtt_ms"] = linux.groupValues[1]
                    values["avg_rtt_ms"] = linux.groupValues[2]
                    values["max_rtt_ms"] = linux.groupValues[3]
                    values["std_dev_ms"] = linux.groupValues[4]
                }
            }
        }

        return values
    }

    private fun fallbackIsReachable(host: String, count: Int, timeoutSeconds: Int): Map<String, String> {
        val reachable = try {
            InetAddress.getByName(host).isReachable(timeoutSeconds * 1000)
        } catch (_: Exception) {
            false
        }
        return mapOf(
            "host" to host,
            "sent" to count.toString(),
            "received" to if (reachable) "1" else "0",
            "loss_percent" to if (reachable) "0.0" else "100.0",
            "reachable" to reachable.toString(),
            "method" to "isReachable"
        )
    }

    companion object {
        const val PLUGIN_ID = "com.systemhalted.mondonode.plugin.icmp"
        const val CAPABILITY_ID = "icmp_ping"
        private const val DEFAULT_COUNT = 3
        private const val DEFAULT_TIMEOUT_SECONDS = 5
    }
}
