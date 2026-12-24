package com.androidharness.app.core

import java.util.Locale

/** Compact binary byte size ("512 B", "1.5 KB", "84.4 MB") for install progress. */
internal fun formatByteSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
    bytes >= 1024 -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
    else -> "${bytes.coerceAtLeast(0)} B"
}
