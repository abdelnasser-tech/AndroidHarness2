package com.androidharness.app.agent

/**
 * Pending streamed deltas for one session.
 *
 * Appends only buffer. [flush] drains and applies while holding the same
 * lock, so a timer flush and a boundary flush can never extract chunks in
 * one order and publish them in another. The run finally path calls flush
 * under NonCancellable before removing the buffer, preserving the tail on
 * stop, cancellation, and uncaught failure.
 */
internal class StreamDeltaCoalescer {
    private val text = StringBuilder()
    private val thinking = StringBuilder()
    private var dirty = false

    @Synchronized
    fun appendText(delta: String) {
        text.append(delta)
        dirty = true
    }

    @Synchronized
    fun appendThinking(delta: String) {
        thinking.append(delta)
        dirty = true
    }

    @Synchronized
    fun discardText() {
        text.setLength(0)
        dirty = thinking.isNotEmpty()
    }

    @Synchronized
    fun flush(apply: (text: String?, thinking: String?) -> Unit) {
        if (!dirty) return
        val nextText = if (text.isNotEmpty()) text.toString().also { text.setLength(0) } else null
        val nextThinking = if (thinking.isNotEmpty()) thinking.toString().also { thinking.setLength(0) } else null
        dirty = false
        if (nextText != null || nextThinking != null) apply(nextText, nextThinking)
    }
}
