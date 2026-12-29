package com.androidharness.app.tools

/**
 * Runtime validity gate for looped device automation and acceptance
 * runs (2026-12-29 spec items 3 and 5). AH2 does not own the agent
 * loop executor, so this lives in the tool-result layer it does
 * control: a shell result whose command is a loop/attempt sequence
 * and whose output carries a binder or keyevent failure signature
 * is marked failed with the exact abort and INVALID verdict lines,
 * and "launched" is never progress. Result-tail text only, no
 * frozen prompt, schema, ordering, or routing change.
 */
internal object AutomationValidity {
    private val binderSignatures = listOf(
        "Failed transaction",
        "DeadObjectException",
        "TransactionTooLargeException",
        "binder rc=2",
        "Background activity start",
        "appops",
    )
    private val keyeventSignatures = listOf(
        "keyevent",
        "injectInputEvent",
        "INJECT_EVENTS",
    )
    private val loopShape = Regex(
        """(?m)(?:^|\s)(?:for|while|until)\s|seq\s+\d|attempt|acceptance|five-return|return\s+\d""",
        RegexOption.IGNORE_CASE,
    )
    private val attemptLine = Regex(
        """(?im)^.*\b(?:attempt|return|try)\s*(\d+)(?:\s*(?:/|of)\s*(\d+))?.*$""",
    )

    data class Verdict(val lines: List<String>, val invalid: Boolean)

    /**
     * Inspect one shell command plus its combined output. Returns
     * abort/verdict lines when a binder or keyevent failure appears
     * inside a loop-shaped command, or when output itself reports
     * invalid attempts. Null when nothing invalid is present.
     */
    fun inspect(command: String, output: String): Verdict? {
        val binder = binderSignatures.firstOrNull {
            output.contains(it, ignoreCase = true)
        }
        val keyevent = keyeventSignatures.firstOrNull {
            output.contains(it, ignoreCase = true) &&
                Regex("""(?i)(fail|error|denied|exception|rc=[1-9])""")
                    .containsMatchIn(output)
        }
        val signature = binder?.let { "binder" to it }
            ?: keyevent?.let { "keyevent" to it }
        val invalidReported = Regex(
            """(?i)\b(\d+)\s*(?:/|of)\s*(\d+)\s+attempts?\s+invalid|attempt\s+(\d+)\s+invalid""",
        ).find(output)
        if (signature == null && invalidReported == null) return null
        if (signature != null && !loopShape.containsMatchIn(command) &&
            !loopShape.containsMatchIn(output)
        ) return null

        val attempts = attemptLine.findAll(output).toList()
        val total = attempts.mapNotNull { it.groupValues[2].toIntOrNull() }
            .maxOrNull() ?: attempts.size.coerceAtLeast(1)
        val firstInvalid = attempts.firstOrNull { m ->
            val line = m.value
            binderSignatures.any { line.contains(it, true) } ||
                keyeventSignatures.any { line.contains(it, true) } ||
                line.contains("invalid", true) || line.contains("fail", true)
        }?.groupValues?.get(1)?.toIntOrNull()
            ?: invalidReported?.groupValues?.get(3)?.toIntOrNull()
            ?: 1
        val invalidCount = maxOf(1, total - firstInvalid + 1)
            .coerceAtMost(total)
        val cause = signature?.second ?: "invalid attempt reported"
        val lines = mutableListOf<String>()
        if (signature != null) {
            lines += "[automation aborted] Attempt $firstInvalid of $total " +
                "failed (${signature.first}: $cause). Remaining " +
                "${total - firstInvalid} attempts skipped. Prior " +
                "\"launched\" status is not progress. Run verdict: INVALID."
        }
        lines += "Run verdict: INVALID ($invalidCount/$total attempts " +
            "invalid; first failure attempt $firstInvalid: $cause). " +
            "Acceptance pending parse is blocked until a clean run " +
            "completes with 0 invalid attempts."
        return Verdict(lines, invalid = true)
    }
}
