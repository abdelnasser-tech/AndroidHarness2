package com.androidharness.app.data.env

/**
 * Shared release-version comparison for managed components (CodeGraph and
 * JADX carried identical copies). UpdateManager keeps its own stricter
 * parser: unparseable versions never count as newer there.
 */

internal fun isNewerVersion(candidate: String, installed: String): Boolean {
    fun parts(v: String) = v.substringBefore('-').substringBefore('+')
        .split('.').map { it.trim().toIntOrNull() ?: 0 }
    val a = parts(candidate)
    val b = parts(installed)
    for (i in 0 until maxOf(a.size, b.size)) {
        val diff = (a.getOrNull(i) ?: 0) - (b.getOrNull(i) ?: 0)
        if (diff != 0) return diff > 0
    }
    return false
}
