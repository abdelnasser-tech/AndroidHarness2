package com.androidharness.app.data

import java.io.File

/** Media never travels in a backup: no image, video, or audio files or embedded blobs. */
object BackupMediaPolicy {
    val EXTENSIONS = setOf(
        "jpg","jpeg","png","gif","webp","bmp","heic","heif","avif","svg","ico","tif","tiff",
        "mp4","mkv","mov","avi","webm","3gp","m4v","mpg","mpeg","wmv","flv",
        "mp3","wav","ogg","oga","m4a","flac","aac","opus","wma","aiff","mid","midi",
    )
    private val dataUri = Regex(
        """data:(?:image|video|audio)/[A-Za-z0-9.+-]+(?:;[^,\s"']*)?,[A-Za-z0-9+/=_%\-]+""",
        RegexOption.IGNORE_CASE,
    )

    fun isMediaPath(path: String): Boolean =
        path.substringAfterLast('/').substringAfterLast('.', "").lowercase() in EXTENSIONS

    /** Extension first, then magic bytes so a renamed media file is still excluded. */
    fun isMediaFile(path: String, file: File): Boolean {
        if (isMediaPath(path) || isMediaPath(file.name)) return true
        if (!file.isFile) return false
        val head = runCatching { file.inputStream().use { it.readNBytes(16) } }.getOrDefault(ByteArray(0))
        return hasMediaMagic(head)
    }

    fun hasMediaMagic(head: ByteArray): Boolean {
        fun ascii(from: Int, text: String) = head.size >= from + text.length &&
            text.indices.all { head[from + it] == text[it].code.toByte() }
        fun bytes(vararg values: Int) = head.size >= values.size &&
            values.indices.all { head[it] == values[it].toByte() }
        return bytes(0xFF, 0xD8, 0xFF) || bytes(0x89,0x50,0x4E,0x47) ||
            (ascii(0, "GIF8")) || (ascii(0, "RIFF") && (ascii(8, "WEBP") || ascii(8, "WAVE") || ascii(8, "AVI "))) ||
            (ascii(0, "BM") && head.size >= 14) || bytes(0,0,1,0) ||
            (head.size >= 12 && ascii(4, "ftyp")) || bytes(0x1A,0x45,0xDF,0xA3) ||
            ascii(0, "ID3") || bytes(0xFF,0xFB) || ascii(0, "OggS") || ascii(0, "fLaC") ||
            ascii(0, "FORM") || head.decodeToString().trimStart().startsWith("<svg", true)
    }

    /** Counts each skipped chat image once, however many messages reference it. */
    class SkippedImageCounter {
        private val seenSkippedImages = mutableSetOf<String>()
        var count = 0; private set
        var bytes = 0L; private set
        fun add(name: String, sizeBytes: Long) {
            if (seenSkippedImages.add(name)) { count++; bytes += sizeBytes.coerceAtLeast(0) }
        }
    }

    data class Stripped(val text: String, val count: Int, val bytes: Long)

    /** Replaces embedded media data URIs with a plain placeholder. */
    fun stripEmbeddedMedia(text: String): Stripped {
        var count = 0
        var bytes = 0L
        val out = dataUri.replace(text) { match ->
            count++
            bytes += match.value.length.toLong()
            "[media excluded from backup]"
        }
        return Stripped(out, count, bytes)
    }
}
