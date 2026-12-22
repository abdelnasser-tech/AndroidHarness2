package com.androidharness.app.tools.mcp

/** Why an allowed server or plugin still cannot run, shown beside its trust state. */
enum class TrustHealthKind { UNSUPPORTED, FAILED }

data class TrustItemHealth(val kind: TrustHealthKind, val reason: String)

/**
 * Everything the Configuration screen needs to badge trust items, gathered
 * off the UI thread: the workspace's servers, which plugin owns each one,
 * the pre-spawn unsupported reason per server name (native dependencies
 * with no Android build, known before any connect attempt), and the last
 * plugin update failure per plugin name.
 */
data class TrustHealthInputs(
    val servers: List<McpServerConfig> = emptyList(),
    val serverPlugin: Map<String, String?> = emptyMap(),
    val staticReasons: Map<String, String> = emptyMap(),
    val pluginProblems: Map<String, String> = emptyMap(),
)

/**
 * Maps trust item keys to their health. Approval and health are different
 * facts: an item can be Allowed and still unsupported or failing, and the
 * screen must say both instead of letting Allowed imply it works.
 *
 * Server health comes from the live status when a connect was attempted
 * (keyed by the workspace connection identity, with the plain name as a
 * fallback for approval notices), then from the static pre-spawn reason,
 * so episodic-memory and private-journal badge as unsupported even before
 * their first doomed launch. A plugin item inherits the worst health of
 * the servers it owns, or its own update failure when its servers are
 * quiet, so a stale or broken plugin is never silent either.
 */
object TrustItemHealthResolver {
    fun resolve(
        items: List<TrustItem>,
        inputs: TrustHealthInputs,
        statuses: Map<String, McpServerStatus>,
        identityFor: (McpServerConfig) -> String,
    ): Map<String, TrustItemHealth> {
        val serverHealth = mutableMapOf<String, TrustItemHealth>()
        inputs.servers.forEach { server ->
            val status = statuses[identityFor(server)] ?: statuses[server.name]
            val health = when (status?.state) {
                "unsupported" -> TrustItemHealth(
                    TrustHealthKind.UNSUPPORTED,
                    status.error?.takeIf(String::isNotBlank)
                        ?: inputs.staticReasons[server.name]
                        ?: "Unsupported on this device. It will not be retried automatically.",
                )
                "failed", "auth" -> TrustItemHealth(
                    TrustHealthKind.FAILED,
                    status.error?.takeIf(String::isNotBlank) ?: "The last connection attempt failed.",
                )
                else -> inputs.staticReasons[server.name]?.let {
                    TrustItemHealth(TrustHealthKind.UNSUPPORTED, it)
                }
            }
            if (health != null) serverHealth[server.name] = health
        }

        val out = mutableMapOf<String, TrustItemHealth>()
        items.forEach { item ->
            when (item.kind) {
                TrustItemKind.SERVER -> {
                    val name = item.key.removePrefix("server:")
                    serverHealth[name]?.let { out[item.key] = it }
                }
                TrustItemKind.PLUGIN -> {
                    val owned = inputs.servers
                        .filter { inputs.serverPlugin[it.name] == item.name }
                        .mapNotNull { serverHealth[it.name] }
                    val worst = owned.firstOrNull { it.kind == TrustHealthKind.UNSUPPORTED }
                        ?: owned.firstOrNull()
                    val health = worst ?: inputs.pluginProblems[item.name]?.let {
                        TrustItemHealth(TrustHealthKind.FAILED, it)
                    }
                    if (health != null) out[item.key] = health
                }
                else -> Unit
            }
        }
        return out
    }
}
