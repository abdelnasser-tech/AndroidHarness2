package com.androidharness.app.data

/**
 * Operit2-style capability tier, applied as execution gating only.
 * Ordinal is strength: READ_ONLY < WORKSPACE_WRITE < FULL.
 * Never filters frozen tool schemas or prompt bytes (cache priority).
 */
@kotlinx.serialization.Serializable
enum class CapabilityMode {
    READ_ONLY,
    WORKSPACE_WRITE,
    FULL;

    companion object {
        fun fromStored(value: String?): CapabilityMode =
            entries.firstOrNull { it.name == value } ?: FULL
    }
}
