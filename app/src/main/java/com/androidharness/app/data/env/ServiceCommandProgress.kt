package com.androidharness.app.data.env

/**
 * Live progress of one command running inside the privileged/root service,
 * polled by the app while the blocking exec binder call is in flight.
 * Diagnostics only: never enters history, the prompt, or the cache prefix.
 * A null field means the runner could not measure it, not that it is zero.
 */
data class ServiceCommandProgress(
    val pid: Int? = null,
    val outputBytes: Long? = null,
    val lastOutputAgeMs: Long? = null,
    val cpuTicks: Long? = null,
    val alive: Boolean? = null,
) {
    fun format(): String = listOfNotNull(
        pid?.let { "pid=$it" },
        outputBytes?.let { "outputBytes=$it" },
        lastOutputAgeMs?.let { "lastOutputAgeMs=$it" },
        cpuTicks?.let { "cpuTicks=$it" },
        alive?.let { "alive=${if (it) 1 else 0}" },
    ).joinToString(";")

    companion object {
        /** Empty/blank means the command is no longer running. */
        fun parse(raw: String?): ServiceCommandProgress? {
            if (raw.isNullOrBlank()) return null
            val fields = raw.split(';').mapNotNull { part ->
                val key = part.substringBefore('=', "").trim()
                val value = part.substringAfter('=', "").trim()
                if (key.isEmpty() || value.isEmpty()) null else key to value
            }.toMap()
            if (fields.isEmpty()) return null
            return ServiceCommandProgress(
                pid = fields["pid"]?.toIntOrNull()?.takeIf { it > 0 },
                outputBytes = fields["outputBytes"]?.toLongOrNull()?.coerceAtLeast(0),
                lastOutputAgeMs = fields["lastOutputAgeMs"]?.toLongOrNull()?.coerceAtLeast(0),
                cpuTicks = fields["cpuTicks"]?.toLongOrNull()?.coerceAtLeast(0),
                alive = fields["alive"]?.let { it == "1" },
            )
        }
    }
}

/**
 * One progress poll result. [limitation] names why no signal is available
 * (old runner, wireless transport) instead of leaving CPU/output "unknown".
 */
data class ServiceProgressPoll(
    val progress: ServiceCommandProgress?,
    val limitation: String? = null,
)
