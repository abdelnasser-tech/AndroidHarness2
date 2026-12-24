package com.androidharness.app.agent

import java.io.File

/**
 * Boot-tagged evidence (G11/T13). Incident evidence belongs to a boot:
 * boot_id plus kernel uptime plus wall clock. A final crossing boots
 * must say previous boot with both ids; a prior boot's blocked stack
 * never proves a later panic without same-boot evidence.
 *
 * The current tag rides env_status tool results (append-only tail),
 * never the system prompt: boot_id/uptime/wall are volatile and would
 * churn the cache prefix every chat and every reboot.
 */
internal object BootEvidenceTagger {
    data class BootTag(val bootId: String, val uptimeSec: Long, val wallMs: Long) {
        fun render(): String =
            "boot_id=$bootId uptimeSec=" +
                (if (uptimeSec >= 0) uptimeSec.toString() else "unknown") +
                " wallMs=$wallMs"
    }

    enum class Relation { SAME, PREVIOUS, UNKNOWN }

    private val bootIdShape = Regex("""[A-Za-z0-9][A-Za-z0-9._-]{2,63}""")
    private val citedBootId = Regex(
        """(?i)\bboot[ _-]?id\s*[:=]\s*([A-Za-z0-9][A-Za-z0-9._-]{2,63})""")

    fun current(nowMs: Long = System.currentTimeMillis()): BootTag? {
        val bootId = runCatching {
            File("/proc/sys/kernel/random/boot_id").readText().trim()
        }.getOrNull()?.takeIf { bootIdShape.matches(it) } ?: return null
        val uptime = runCatching {
            File("/proc/uptime").readText().trim().substringBefore(' ')
                .toDouble().toLong()
        }.getOrDefault(-1L)
        return BootTag(bootId, uptime, nowMs)
    }

    /** Boot ids a text explicitly cites as `boot_id=<id>`, distinct, in order. */
    fun extractBootIds(text: String): List<String> =
        citedBootId.findAll(text)
            .map { it.groupValues[1].trimEnd('.', ',', ';', ')', ']') }
            .filter { it.isNotBlank() }
            .distinct()
            .toList()

    /**
     * Artifacts that are previous-boot by construction: last_kmsg is
     * always the boot before this one, and a dumpstate_lastkmsg file
     * belongs to the boot that ended in that panic.
     */
    fun citesPreviousBootArtifact(text: String): Boolean {
        val lower = text.lowercase()
        return "last_kmsg" in lower || "dumpstate_lastkmsg" in lower
    }

    fun relation(evidenceBootId: String, current: BootTag?): Relation = when {
        evidenceBootId.isBlank() || current == null -> Relation.UNKNOWN
        evidenceBootId == current.bootId -> Relation.SAME
        else -> Relation.PREVIOUS
    }

    /** True when [evidenceBootId] is provably not the current boot. */
    fun isPreviousBoot(evidenceBootId: String, current: BootTag?): Boolean =
        relation(evidenceBootId, current) == Relation.PREVIOUS

    fun crossingLabel(evidenceBootId: String, current: BootTag?): String =
        when (relation(evidenceBootId, current)) {
            Relation.PREVIOUS ->
                "previous boot (evidence boot_id=$evidenceBootId, " +
                    "current boot_id=${current!!.bootId})"
            Relation.SAME -> "same boot (boot_id=${current!!.bootId})"
            // Unknown is not same: an untagged artifact or an unreadable
            // current boot_id must never be conflated with this boot.
            Relation.UNKNOWN ->
                "boot unknown (evidence boot_id=" +
                    (evidenceBootId.ifBlank { "untagged" }) +
                    ", current boot_id=" + (current?.bootId ?: "unreadable") + ")"
        }
}
