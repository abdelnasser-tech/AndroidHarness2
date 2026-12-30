package com.androidharness.app.ui.chat

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role

/**
 * Cold-start guard for ttsAlwaysSpeak (4.1-168). The old logic
 * seeded known message ids from the first emission, so restored or
 * paginated historical assistant messages arriving in a later
 * emission looked fresh and were auto-spoken on open, taking audio
 * focus from whatever was playing in the background.
 *
 * Only a message created after the chat finished loading speaks:
 * seeding completes when loading finishes and records a createdAt
 * watermark; later emissions speak only unseen assistant messages
 * newer than that watermark. Older history arriving after seeding
 * is marked known silently. Turning the setting on with a chat
 * open reseeds, so history is never read.
 */
internal object TtsAutoSpeakGuard {
    data class State(
        val sessionId: String? = null,
        val enabled: Boolean = false,
        val seeded: Boolean = false,
        val knownIds: Set<String> = emptySet(),
        val watermarkMs: Long = 0L,
        /** First loaded-but-empty emission time; 0 = none seen. */
        val emptyLoadedAtMs: Long = 0L,
    )

    data class Decision(val state: State, val speakIds: List<String>)

    fun onEmission(
        previous: State,
        enabled: Boolean,
        sessionId: String?,
        isLoadingMessages: Boolean,
        messages: List<ChatMessage>,
        nowMs: Long = System.currentTimeMillis(),
    ): Decision {
        if (!enabled) {
            return Decision(State(sessionId = sessionId, enabled = false), emptyList())
        }
        // Session switch or setting just turned on: start unseeded so
        // whatever is already in the chat is history, never speech.
        val base = if (previous.sessionId != sessionId || !previous.enabled) {
            State(sessionId = sessionId, enabled = true)
        } else {
            previous
        }
        val ids = messages.mapNotNull { it.id }.toSet()
        val maxCreatedAt = messages.maxOfOrNull { it.createdAt } ?: 0L
        if (!base.seeded) {
            // Loaded but empty: restored history may still be on
            // its way, so seeding must not complete at watermark 0
            // (4.1-169). Remember when the empty emission landed;
            // messages created at or before it are history, a reply
            // created after it in a genuinely new chat still speaks.
            if (!isLoadingMessages && messages.isEmpty()) {
                return Decision(
                    base.copy(
                        emptyLoadedAtMs = if (base.emptyLoadedAtMs > 0) {
                            base.emptyLoadedAtMs
                        } else nowMs,
                    ),
                    emptyList(),
                )
            }
            if (!isLoadingMessages && base.emptyLoadedAtMs > 0) {
                val speak = messages.filter {
                    it.id != null && it.role == Role.ASSISTANT &&
                        it.toolCallId == null && it.text.isNotBlank() &&
                        it.createdAt > base.emptyLoadedAtMs
                }.mapNotNull { it.id }
                return Decision(
                    base.copy(
                        seeded = true,
                        knownIds = base.knownIds + ids,
                        watermarkMs = maxOf(base.watermarkMs, maxCreatedAt),
                    ),
                    speak,
                )
            }
            return Decision(
                base.copy(
                    seeded = !isLoadingMessages,
                    knownIds = base.knownIds + ids,
                    watermarkMs = maxOf(base.watermarkMs, maxCreatedAt),
                ),
                emptyList(),
            )
        }
        val fresh = messages.filter { it.id != null && it.id !in base.knownIds }
        val speak = fresh.filter {
            it.role == Role.ASSISTANT && it.toolCallId == null &&
                it.text.isNotBlank() && it.createdAt > base.watermarkMs
        }.mapNotNull { it.id }
        return Decision(
            base.copy(knownIds = base.knownIds + fresh.mapNotNull { it.id }),
            speak,
        )
    }
}
