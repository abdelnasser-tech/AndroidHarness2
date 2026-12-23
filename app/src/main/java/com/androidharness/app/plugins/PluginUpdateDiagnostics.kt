package com.androidharness.app.plugins

import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import javax.net.ssl.SSLException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Network verdict for an update or guard probe. Site-down is never asserted from one local failure. */
enum class UpdateNetworkKind(val label: String) {
    NONE("none"),
    INTENTIONAL_BLOCK("intentional block reported"),
    DNS_FAILURE("DNS lookup failed"),
    TCP_DROP("TCP connect dropped or timed out"),
    TLS_FAILURE("TLS handshake failed"),
    HTTP_ERROR("HTTP error"),
    SITE_DOWN_POSSIBLE("site or source may be down, not proven"),
    LOCAL_NETWORK_LIKELY("local network or guard likely"),
    TIMEOUT("update timed out"),
    UNKNOWN("unknown"),
}

data class PluginUpdateTimelineEvent(val at: Long, val kind: String, val detail: String)

/**
 * Redacted diagnostics for one plugin/component update attempt.
 * Host only, never a full source URL, token, package contents, or headers.
 */
data class PluginUpdateDiagnostic(
    val plugin: String,
    val installedVersion: String,
    val sourceKind: String,
    val sourceHost: String?,
    val startedAt: Long,
    val updatedAt: Long,
    val phase: String,
    val bytesDownloaded: Long = 0,
    val totalBytes: Long? = null,
    val lastProgressAt: Long = startedAt,
    val timeoutMs: Long,
    val retryState: String = "retry from Plugins or next automatic interval",
    val installedPreserved: Boolean = true,
    val networkKind: UpdateNetworkKind = UpdateNetworkKind.NONE,
    val error: String? = null,
    val timeline: List<PluginUpdateTimelineEvent> = emptyList(),
) {
    fun summary(now: Long = updatedAt): String {
        val host = sourceHost?.let { " from $it" }.orEmpty()
        val bytes = if (bytesDownloaded > 0 || totalBytes != null)
            ", ${bytesDownloaded}/${totalBytes?.toString() ?: "unknown"} bytes" else ""
        val quiet = formatUpdateDuration(now - lastProgressAt)
        val reason = error ?: networkKind.label
        val preserved = if (installedPreserved) "Installed version $installedVersion preserved"
            else "Updated version installed but runtime needs attention; previous version $installedVersion not preserved"
        return "$phase$host$bytes, last progress $quiet ago, timeout ${formatUpdateDuration(timeoutMs)}, " +
            "${networkKind.label}: $reason. $preserved; $retryState."
    }

    fun copyText(now: Long = updatedAt): String = buildString {
        appendLine("AH2 plugin update diagnostics")
        appendLine("Plugin: ${sanitizeUpdateText(plugin)}")
        appendLine("Installed version: ${sanitizeUpdateText(installedVersion)}")
        appendLine("Installed preserved: $installedPreserved")
        appendLine("Source kind: ${sanitizeUpdateText(sourceKind)}")
        appendLine("Source host: ${sourceHost ?: "unknown"}")
        appendLine("Phase: $phase")
        appendLine("Elapsed: ${formatUpdateDuration(now - startedAt)}")
        appendLine("Last progress age: ${formatUpdateDuration(now - lastProgressAt)}")
        appendLine("Bytes downloaded: $bytesDownloaded")
        appendLine("Total bytes: ${totalBytes ?: "unknown"}")
        appendLine("Timeout: ${formatUpdateDuration(timeoutMs)}")
        appendLine("Network verdict: ${networkKind.label}")
        appendLine("Retry state: ${sanitizeUpdateText(retryState)}")
        error?.let { appendLine("Error: ${sanitizeUpdateText(it)}") }
        timeline.forEach { event ->
            appendLine(
                "Timeline +${formatUpdateDuration(event.at - startedAt)}: " +
                    "${sanitizeUpdateText(event.kind)}: ${sanitizeUpdateText(event.detail)}"
            )
        }
    }.trimEnd()
}

class PluginUpdateTracker(
    plugin: String,
    installedVersion: String,
    sourceKind: String,
    sourceHost: String?,
    private val timeoutMs: Long,
    startedAt: Long = System.currentTimeMillis(),
) {
    private var current = PluginUpdateDiagnostic(
        plugin = plugin,
        installedVersion = installedVersion,
        sourceKind = sourceKind,
        sourceHost = sanitizeUpdateHost(sourceHost),
        startedAt = startedAt,
        updatedAt = startedAt,
        phase = "resolving source",
        lastProgressAt = startedAt,
        timeoutMs = timeoutMs,
        timeline = listOf(PluginUpdateTimelineEvent(startedAt, "update started", sourceKind)),
    )

    @Synchronized fun snapshot(): PluginUpdateDiagnostic = current

    @Synchronized
    fun phase(
        phase: String,
        detail: String = phase,
        now: Long = System.currentTimeMillis(),
        sourceHost: String? = null,
    ) {
        current = current.copy(
            phase = sanitizeUpdateText(phase).take(80),
            sourceHost = sanitizeUpdateHost(sourceHost) ?: current.sourceHost,
            updatedAt = now,
            lastProgressAt = now,
        ).record(now, "phase", detail)
    }

    @Synchronized
    fun network(phase: String, host: String?, now: Long = System.currentTimeMillis()) {
        val label = when (phase) {
            "dnsStart" -> "DNS lookup"
            "dnsEnd" -> "DNS lookup done"
            "tcpConnectStart" -> "TCP connect"
            "tcpConnectEnd" -> "TCP connect done"
            "tlsStart" -> "TLS handshake"
            "tlsEnd" -> "TLS handshake done"
            "headersStart", "headersEnd" -> "waiting for HTTP headers"
            else -> phase
        }
        current = current.copy(
            phase = label,
            sourceHost = sanitizeUpdateHost(host) ?: current.sourceHost,
            updatedAt = now,
            lastProgressAt = now,
        ).record(now, "network", "$label ${sanitizeUpdateHost(host) ?: current.sourceHost ?: "host unknown"}")
    }

    @Synchronized
    fun progress(
        phase: String,
        bytes: Long,
        total: Long?,
        detail: String = phase,
        now: Long = System.currentTimeMillis(),
    ) {
        val changed = bytes != current.bytesDownloaded || phase != current.phase
        current = current.copy(
            phase = sanitizeUpdateText(phase).take(80),
            bytesDownloaded = bytes.coerceAtLeast(0),
            totalBytes = total?.takeIf { it >= 0 } ?: current.totalBytes,
            updatedAt = now,
            lastProgressAt = if (changed) now else current.lastProgressAt,
        )
        if (changed) current = current.record(now, "progress", "$detail ${current.bytesDownloaded}/${current.totalBytes ?: "unknown"} bytes")
    }

    @Synchronized
    fun fail(
        error: Throwable?,
        message: String,
        timedOut: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): PluginUpdateDiagnostic {
        val kind = classifyUpdateNetwork(error, message, timedOut, current.phase)
        current = current.copy(
            phase = "failed during ${current.phase}",
            updatedAt = now,
            networkKind = kind,
            error = sanitizeUpdateText(message),
            installedPreserved = true,
        ).record(now, "failed", "${kind.label}: ${sanitizeUpdateText(message)}")
        return current
    }

    @Synchronized
    fun runtimeProblem(message: String, now: Long = System.currentTimeMillis()): PluginUpdateDiagnostic {
        current = current.copy(
            phase = "installed, runtime needs attention",
            updatedAt = now,
            networkKind = classifyUpdateNetwork(null, message, false, current.phase),
            error = sanitizeUpdateText(message),
            installedPreserved = false,
        ).record(now, "runtime problem", sanitizeUpdateText(message))
        return current
    }

    private fun PluginUpdateDiagnostic.record(now: Long, kind: String, detail: String): PluginUpdateDiagnostic {
        val safeKind = sanitizeUpdateText(kind).take(48)
        val safeDetail = sanitizeUpdateText(detail).take(180)
        val last = timeline.lastOrNull()
        if (last != null && last.kind == safeKind && last.detail == safeDetail && now - last.at < 1_000) return this
        return copy(timeline = (timeline + PluginUpdateTimelineEvent(now, safeKind, safeDetail)).takeLast(20))
    }
}

fun classifyUpdateNetwork(
    error: Throwable?,
    message: String?,
    timedOut: Boolean = false,
    phase: String = "",
): UpdateNetworkKind {
    val text = listOfNotNull(error?.javaClass?.simpleName, error?.message, message, phase)
        .joinToString(" ").lowercase(Locale.US)
    return when {
        listOf("blocked by", "intentionally blocked", "guard blocked", "firewall blocked",
            "policy blocked", "domain blocked", "access blocked by").any { it in text } ->
            UpdateNetworkKind.INTENTIONAL_BLOCK
        error is UnknownHostException || listOf("unknownhost", "unable to resolve host",
            "no address associated", "name or service not known", "dns lookup failed").any { it in text } ->
            UpdateNetworkKind.DNS_FAILURE
        error is SSLException || listOf("ssl", "tls", "certificate", "handshake").any { it in text } ->
            UpdateNetworkKind.TLS_FAILURE
        error is ConnectException || listOf("failed to connect", "connection refused",
            "connection reset", "tcp connect", "connect timed out").any { it in text } ->
            UpdateNetworkKind.TCP_DROP
        Regex("http\\s*(5\\d\\d)").containsMatchIn(text) -> UpdateNetworkKind.SITE_DOWN_POSSIBLE
        Regex("http\\s*[45]\\d\\d").containsMatchIn(text) || "returned http" in text ->
            UpdateNetworkKind.HTTP_ERROR
        timedOut || error is SocketTimeoutException || "timed out" in text || "timeout" in text ->
            if ("dns" in text || "tcp" in text || "connect" in text) UpdateNetworkKind.LOCAL_NETWORK_LIKELY
            else UpdateNetworkKind.TIMEOUT
        listOf("network is unreachable", "no route to host", "local network").any { it in text } ->
            UpdateNetworkKind.LOCAL_NETWORK_LIKELY
        else -> UpdateNetworkKind.UNKNOWN
    }
}

fun pluginSourceHost(origin: PluginOrigin): String? = when (origin.kind) {
    "npm" -> "registry.npmjs.org"
    "github" -> "github.com"
    "git", "url" -> sanitizeUpdateHost(origin.target)
    else -> null
}

fun sanitizeUpdateHost(raw: String?): String? {
    val value = raw?.trim()?.takeIf(String::isNotBlank) ?: return null
    val host = value.substringAfter("://", value)
        .substringBefore('/').substringBefore('?').substringBefore('#')
        .substringAfter('@').substringBefore(':').trim().lowercase(Locale.US)
    return host.takeIf { Regex("[a-z0-9][a-z0-9.-]{0,252}").matches(it) && ".." !in it }
}

fun sanitizeUpdateText(raw: String): String = raw
    .replace(Regex("https?://[^\\s]+"), "[url]")
    .replace(Regex("(?i)(authorization|api[_-]?key|token|secret|password)\\s*[:=]\\s*[^\\s,;]+"), "$1=[redacted]")
    .replace(Regex("[A-Za-z0-9_\\-]{32,}"), "[redacted]")
    .replace(Regex("\\s+"), " ")
    .trim()
    .take(500)

fun formatUpdateDuration(ms: Long): String {
    val seconds = (ms.coerceAtLeast(0) + 999) / 1000
    return when {
        seconds < 60 -> "${seconds}s"
        seconds < 3600 -> "${seconds / 60}m ${seconds % 60}s"
        else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
    }
}

/** Carries the active update tracker into nested resolve/download calls. */
class PluginUpdateContext(val tracker: PluginUpdateTracker) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PluginUpdateContext>
}
