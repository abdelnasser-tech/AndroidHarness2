package com.androidharness.app.ui.settings

enum class DiagnosticState(val label: String) {
    READY("Ready"), ISSUE("Needs attention"), OFF("Off"), NOT_CHECKED("Not checked"), CHECKING("Checking…"), INSTALLED("Installed"), REACHABLE("Catalog reachable"),
}

enum class DiagnosticArea(val label: String) {
    PROVIDER("Default provider"), STORAGE("Storage access"), WORKSPACE("Default workspace"), LINUX("Linux tools"), SHIZUKU("Shizuku"), SSH("SSH workspaces"), MCP("Connected tools"), NOTIFICATIONS("Notifications"),
}

enum class CatalogCheck(val detail: String) {
    NOT_CHECKED("Check the model list to test access. Sending a model request is a separate check."),
    CHECKING("Contacting the provider…"),
    REACHABLE("The provider returned models. Model generation and quota have not been tested."),
    EMPTY("The provider returned no models. Check the provider address and account access."),
    AUTH("Sign-in or API key access was rejected. Reconnect or update the key."),
    RATE_LIMIT("The provider is limiting requests. Wait and retry, or choose another provider."),
    FAILED("Could not reach the model list. Check your connection and provider address, then retry."),
    TIMEOUT("The check timed out. Check your connection and retry."),
}

fun catalogFailure(message: String): CatalogCheck = when {
    Regex("\\b(401|403)\\b").containsMatchIn(message) -> CatalogCheck.AUTH
    Regex("\\b429\\b").containsMatchIn(message) -> CatalogCheck.RATE_LIMIT
    else -> CatalogCheck.FAILED
}

fun shizukuDiagnostic(granted: Boolean, ready: Boolean, binding: Boolean, failed: Boolean): DiagnosticState = when {
    !granted -> DiagnosticState.OFF
    ready -> DiagnosticState.READY
    binding -> DiagnosticState.CHECKING
    failed -> DiagnosticState.ISSUE
    else -> DiagnosticState.NOT_CHECKED
}

/**
 * Provenance is caller-built free text, so it must not be able to forge
 * extra report lines or grow unbounded: one line, conventional
 * provenance characters only (versionCode, head, timestamp, timezone,
 * device model, ABI, package), capped.
 */
private fun sanitizedProvenance(raw: String): String =
    raw.filter { it.isLetterOrDigit() || it in " .:=+-/_()" }
        .replace(Regex(" +"), " ").trim().take(300)

/**
 * Device-forensics discipline carried by the export itself, so whoever
 * investigates from a pasted report inherits the rules. This lives in
 * the user-shared report text only: never in the frozen system prompt
 * or tool schemas, so it cannot disturb the prompt cache prefix.
 */
private val FORENSICS_DISCIPLINE = listOf(
    "Search incident memory first, bound every grep and log read, and trace the caller chain before patching.",
    "Authorship and cause are UNPROVEN until evidence ties an actor to the action; label claims VERIFIED, INFERRED, or UNPROVEN.",
    "Check the mount namespace before claiming a file or process is absent; visibility differs per namespace.",
    "Never launch apps with monkey; use am start or an explicit intent.",
    "Do not change accelerometer_rotation or other rotation settings as a diagnostic probe.",
    "No logcat shell loops or unbounded dumps; use bounded, filtered log reads.",
    "No service.d writes or installs without explicit approval.",
    "Never suggest or run re-snoozing notification 9101 to silence spam; snoozing is a workaround, never the fix. Option A BigText-only (zero progress style/extras) is already implemented since 4.1-104; if spam returns, report it and stop.",
)

/** Export a whitelist of states, never configuration, names, paths or raw errors. */
fun diagnosticReport(version: String, androidApi: Int, states: Map<DiagnosticArea, DiagnosticState>,
    providerCount: Int, enabledToolCount: Int,
    provenance: String? = null, notificationDiagnostic: String? = null): String = buildString {
    appendLine("AndroidHarness troubleshooting")
    // Only a build version's conventional characters may enter the export.
    appendLine("App: ${version.filter { it.isLetterOrDigit() || it in ".-+" }.take(40)}")
    appendLine("Android API: $androidApi")
    provenance?.let { sanitizedProvenance(it).takeIf { line -> line.isNotEmpty() }?.let { line -> appendLine(line) } }
    notificationDiagnostic?.let { appendLine("Running notification: $it") }
    appendLine("Scope: default provider and default workspace")
    states.forEach { (area, state) -> appendLine("${area.label}: ${state.label}") }
    appendLine("Saved providers: $providerCount")
    appendLine("Enabled MCP servers: $enabledToolCount")
    appendLine("Catalog access does not confirm model generation or remaining quota.")
    appendLine("Credentials, endpoints, names, file paths, chats and raw logs are excluded.")
    appendLine("Device forensics discipline for whoever investigates from this report:")
    FORENSICS_DISCIPLINE.forEach { appendLine("- $it") }
}
