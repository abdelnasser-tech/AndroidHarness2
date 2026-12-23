package com.androidharness.app.agent

import java.io.File

/**
 * Boot-tagged evidence (T13). Incident evidence belongs to a boot:
 * boot_id plus kernel uptime plus wall clock. A final crossing boots
 * must say previous boot with both ids; a prior boot's blocked stack
 * never proves a later panic without same-boot evidence.
 */
internal object BootEvidenceTagger {
    data class BootTag(val bootId: String, val uptimeSec: Long, val wallMs: Long) {
        fun render(): String =
            "boot_id=$bootId uptimeSec=$uptimeSec wallMs=$wallMs"
    }

    fun current(nowMs: Long = System.currentTimeMillis()): BootTag? {
        val bootId = runCatching {
            File("/proc/sys/kernel/random/boot_id").readText().trim()
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val uptime = runCatching {
            File("/proc/uptime").readText().trim().substringBefore(' ')
                .toDouble().toLong()
        }.getOrDefault(-1L)
        return BootTag(bootId, uptime, nowMs)
    }

    /** True when [evidenceBootId] is not the current boot. */
    fun isPreviousBoot(evidenceBootId: String, current: BootTag?): Boolean =
        current != null && evidenceBootId.isNotBlank() &&
            evidenceBootId != current.bootId

    fun crossingLabel(evidenceBootId: String, current: BootTag?): String =
        if (isPreviousBoot(evidenceBootId, current)) {
            "previous boot (evidence boot_id=$evidenceBootId, " +
                "current boot_id=${current!!.bootId})"
        } else {
            "same boot (boot_id=${current?.bootId ?: evidenceBootId})"
        }
}
