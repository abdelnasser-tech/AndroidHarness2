package com.androidharness.app.tools

/**
 * Plain explanation for shell exit codes models routinely misread.
 * Device case: exit 141 (SIGPIPE) from piping dumpsys into head was
 * treated as a command failure; the producer was fine, the consumer
 * closed the pipe. 126/127 are shell conventions, 130/137/141 are
 * 128+signal. Returns null for ordinary codes so output stays lean.
 */
internal fun exitCodeExplanation(code: Int): String? = when (code) {
    126 -> "[exit 126 = found but not executable: check permissions/shebang, " +
        "or invoke via its interpreter; do not retry unchanged]"
    127 -> "[exit 127 = command not found: verify the name/path or install it; " +
        "do not retry unchanged]"
    130 -> "[exit 130 = SIGINT (128+2): interrupted, e.g. Ctrl+C or a cancel; " +
        "output above is partial]"
    137 -> "[exit 137 = SIGKILL (128+9): force-killed — OOM, hang guard, or " +
        "system reclaim; output above is partial, retry smaller/background]"
    141 -> "[exit 141 = SIGPIPE (128+13): the downstream consumer (head/grep -m) " +
        "closed the pipe early; the producer did not necessarily fail and output " +
        "above is truncated by the consumer. To see everything, redirect to a " +
        "file and read it, or drop the early-closing pipe stage]"
    else -> null
}
