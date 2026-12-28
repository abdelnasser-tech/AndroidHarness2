package com.androidharness.app.core

import java.security.MessageDigest
import java.util.Base64
import java.util.zip.CRC32

/** Structural validation for provider image payloads. Hashes only in diagnostics. */
internal object ImagePayloadValidator {
    data class Result(
        val valid: Boolean,
        val mime: String,
        val bytes: Int,
        val width: Int = 0,
        val height: Int = 0,
        val hash: String,
        val reason: String = "",
        val repairedMime: Boolean = false,
    )
    data class Diagnostic(
        val messageIndex: Int, val imageIndex: Int, val pathHash: String,
        val reason: String, val bytes: Int, val mime: String,
    ) {
        fun render(): String =
            "msg=$messageIndex image=$imageIndex pathHash=$pathHash reason=$reason bytes=$bytes mime=$mime"
    }
    private const val MAX_BYTES = 32 * 1024 * 1024
    private val cache = object : LinkedHashMap<String, Result>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Result>) = size > 256
    }

    fun validate(image: ImageData): Result {
        val key = sha256((image.mime + "\u0000" + image.base64).toByteArray())
        synchronized(cache) { cache[key]?.let { return it } }
        val result = validateUncached(image)
        synchronized(cache) { cache[key] = result }
        return result
    }

    fun validateBytes(bytes: ByteArray, declaredMime: String): Result {
        val hash = sha256(bytes).take(16)
        fun bad(reason: String, mime: String = declaredMime) =
            Result(false, mime, bytes.size, hash = hash, reason = reason)
        if (bytes.isEmpty()) return bad("empty")
        if (bytes.size > MAX_BYTES) return bad("tooLarge")
        val text = bytes.take(256).toByteArray().toString(Charsets.UTF_8).trim()
        if (text.startsWith("/") || text.startsWith("file:") || text.startsWith("content:")) {
            return bad("pathPayload")
        }
        val detected = when {
            startsWith(bytes, byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)) -> "image/png"
            startsWith(bytes, byteArrayOf(0xff.toByte(), 0xd8.toByte())) -> "image/jpeg"
            startsWith(bytes, "GIF87a".toByteArray()) || startsWith(bytes, "GIF89a".toByteArray()) -> "image/gif"
            bytes.size >= 12 && bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" &&
                bytes.copyOfRange(8, 12).toString(Charsets.US_ASCII) == "WEBP" -> "image/webp"
            else -> return bad("unknownMagic")
        }
        val dims = when (detected) {
            "image/png" -> pngDimensions(bytes) ?: return bad("truncatedPng", detected)
            "image/jpeg" -> jpegDimensions(bytes) ?: return bad("truncatedJpeg", detected)
            "image/gif" -> gifDimensions(bytes) ?: return bad("truncatedGif", detected)
            else -> webpDimensions(bytes) ?: return bad("truncatedWebp", detected)
        }
        if (dims.first !in 1..16384 || dims.second !in 1..16384 ||
            dims.first.toLong() * dims.second > 100_000_000L) return bad("badDimensions", detected)
        return Result(true, detected, bytes.size, dims.first, dims.second, hash,
            repairedMime = declaredMime.lowercase() != detected)
    }

    fun payloadHash(image: ImageData): String {
        val compact = image.base64.filterNot { it.isWhitespace() }
        val bytes = runCatching { Base64.getDecoder().decode(compact) }.getOrNull()
        return sha256(bytes ?: compact.toByteArray())
    }

    /** Android Base64.NO_WRAP equivalent: standard padded, no line breaks. */
    fun canonicalBase64(bytes: ByteArray): String =
        Base64.getEncoder().encodeToString(bytes)

    private fun validateUncached(image: ImageData): Result {
        val compact = image.base64.filterNot { it.isWhitespace() }
        if (compact.isEmpty()) return Result(false, image.mime, 0, hash = sha256(ByteArray(0)).take(16), reason = "emptyBase64")
        val bytes = try { Base64.getDecoder().decode(compact) } catch (_: Exception) {
            return Result(false, image.mime, 0, hash = sha256(compact.toByteArray()).take(16), reason = "invalidBase64")
        }
        // NO_WRAP roundtrip: canonical re-encode, decode again, hash must match.
        val roundtrip = runCatching {
            Base64.getDecoder().decode(canonicalBase64(bytes))
        }.getOrNull()
        if (roundtrip == null || sha256(roundtrip) != sha256(bytes)) {
            return Result(false, image.mime, bytes.size,
                hash = sha256(bytes).take(16), reason = "base64Roundtrip")
        }
        return validateBytes(bytes, image.mime)
    }

    /** Correct mime, omit corrupt images with a text placeholder, return diagnostics. */
    fun sanitize(messages: List<ChatMessage>): Pair<List<ChatMessage>, List<Diagnostic>> {
        val diagnostics = mutableListOf<Diagnostic>()
        val out = messages.mapIndexed { messageIndex, message ->
            if (message.imageData.isEmpty()) return@mapIndexed message
            val kept = mutableListOf<ImageData>()
            val notes = mutableListOf<String>()
            message.imageData.forEachIndexed { imageIndex, image ->
                val result = validate(image)
                if (result.valid) {
                    val compact = image.base64.filterNot { it.isWhitespace() }
                    val canonical = canonicalBase64(Base64.getDecoder().decode(compact))
                    // Valid old images are never re-encoded. Preserve the
                    // exact base64 string when it is already NO_WRAP;
                    // canonicalize only wrapped encodings, bytes unchanged.
                    kept += if (result.mime == image.mime && image.base64 == canonical) image
                        else image.copy(mime = result.mime, base64 = canonical)
                } else {
                    val ref = message.images.getOrNull(imageIndex)
                    val path = ref?.workspacePath ?: ref?.name ?: "image-$imageIndex"
                    val diag = Diagnostic(messageIndex, imageIndex,
                        sha256(path.toByteArray()).take(16), result.reason,
                        result.bytes, image.mime)
                    diagnostics += diag
                    notes += "[Corrupt image omitted before send: ${diag.render()}]"
                }
            }
            if (notes.isEmpty() && kept == message.imageData) message else message.copy(
                text = listOf(message.text, notes.joinToString("\n"))
                    .filter { it.isNotBlank() }.joinToString("\n"),
                imageData = kept)
        }
        return out to diagnostics
    }

    private fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean =
        bytes.size >= prefix.size && prefix.indices.all { bytes[it] == prefix[it] }
    private fun u32(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 255) shl 24) or ((bytes[offset + 1].toLong() and 255) shl 16) or
            ((bytes[offset + 2].toLong() and 255) shl 8) or (bytes[offset + 3].toLong() and 255)
    private fun pngDimensions(bytes: ByteArray): Pair<Int, Int>? {
        var offset = 8; var dims: Pair<Int, Int>? = null; var sawIend = false
        while (offset + 12 <= bytes.size) {
            val length = u32(bytes, offset)
            if (length > Int.MAX_VALUE || offset + 12 + length > bytes.size) return null
            val type = bytes.copyOfRange(offset + 4, offset + 8).toString(Charsets.US_ASCII)
            val crc = CRC32(); crc.update(bytes, offset + 4, 4 + length.toInt())
            if (crc.value != u32(bytes, offset + 8 + length.toInt())) return null
            if (dims == null && type != "IHDR") return null
            if (type == "IHDR") {
                if (length != 13L) return null
                dims = u32(bytes, offset + 8).toInt() to u32(bytes, offset + 12).toInt()
            }
            offset += 12 + length.toInt()
            if (type == "IEND") { sawIend = true; break }
        }
        return if (sawIend && offset == bytes.size) dims else null
    }
    private fun jpegDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 4 || bytes[bytes.lastIndex - 1] != 0xff.toByte() ||
            bytes[bytes.lastIndex] != 0xd9.toByte()) return null
        var offset = 2; var dims: Pair<Int, Int>? = null; var sawSos = false
        while (offset + 3 < bytes.size) {
            if (bytes[offset] != 0xff.toByte()) return null
            var marker = bytes[offset + 1].toInt() and 255
            while (marker == 0xff && offset + 2 < bytes.size) { offset++; marker = bytes[offset + 1].toInt() and 255 }
            if (marker == 0xd9) break
            if (marker == 0x01 || marker in 0xd0..0xd7) { offset += 2; continue }
            if (offset + 3 >= bytes.size) return null
            val length = ((bytes[offset + 2].toInt() and 255) shl 8) or (bytes[offset + 3].toInt() and 255)
            if (length < 2 || offset + 2 + length > bytes.size) return null
            if (marker in setOf(0xc0, 0xc1, 0xc2, 0xc3, 0xc5, 0xc6, 0xc7, 0xc9, 0xca, 0xcb, 0xcd, 0xce, 0xcf)) {
                if (length < 7) return null
                val h = ((bytes[offset + 5].toInt() and 255) shl 8) or (bytes[offset + 6].toInt() and 255)
                val w = ((bytes[offset + 7].toInt() and 255) shl 8) or (bytes[offset + 8].toInt() and 255)
                dims = w to h
            }
            offset += 2 + length
            if (marker == 0xda) { sawSos = true; break }
        }
        return if (sawSos) dims else null
    }
    private fun gifDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 14 || bytes.last() != 0x3b.toByte()) return null
        val w = (bytes[6].toInt() and 255) or ((bytes[7].toInt() and 255) shl 8)
        val h = (bytes[8].toInt() and 255) or ((bytes[9].toInt() and 255) shl 8)
        return w to h
    }
    private fun webpDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 30) return null
        val riffSize = (bytes[4].toLong() and 255) or ((bytes[5].toLong() and 255) shl 8) or
            ((bytes[6].toLong() and 255) shl 16) or ((bytes[7].toLong() and 255) shl 24)
        if (riffSize + 8 != bytes.size.toLong()) return null
        // VP8X carries canvas size; other WebP variants are accepted structurally
        // with bounded placeholder dimensions, BitmapFactory decode gates resolve.
        return if (bytes.copyOfRange(12, 16).toString(Charsets.US_ASCII) == "VP8X") {
            val w = 1 + (bytes[24].toInt() and 255) + ((bytes[25].toInt() and 255) shl 8) +
                ((bytes[26].toInt() and 255) shl 16)
            val h = 1 + (bytes[27].toInt() and 255) + ((bytes[28].toInt() and 255) shl 8) +
                ((bytes[29].toInt() and 255) shl 16)
            w to h
        } else 1 to 1
    }
    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
}

internal fun invalidImageLocation(error: String): Pair<Int, Int>? {
    if (!error.contains("invalid image", ignoreCase = true)) return null
    val match = Regex("input\\[(\\d+)]\\.content\\[(\\d+)]").find(error) ?: return null
    return match.groupValues[1].toInt() to match.groupValues[2].toInt()
}

data class ResponsesImageSlot(
    val inputIndex: Int,
    val contentIndex: Int,
    val imageHash: String,
    val occurrence: Int,
    val mime: String,
)

fun selectInvalidImageSlot(
    slots: List<ResponsesImageSlot>, error: String,
): ResponsesImageSlot? {
    val (inputIndex, contentIndex) = invalidImageLocation(error) ?: return null
    return slots.singleOrNull {
        it.inputIndex == inputIndex && it.contentIndex == contentIndex
    }
}

/** Drop only the exact provider-named slot, matched by payload hash occurrence. */
internal fun dropImageSlot(
    messages: List<ChatMessage>, slot: ResponsesImageSlot,
): Pair<List<ChatMessage>, ImagePayloadValidator.Diagnostic>? {
    var seen = -1
    for ((messageIndex, message) in messages.withIndex()) {
        for ((imageIndex, image) in message.imageData.withIndex()) {
            if (ImagePayloadValidator.payloadHash(image) != slot.imageHash) continue
            seen++
            if (seen != slot.occurrence) continue
            val ref = message.images.getOrNull(imageIndex)
            val path = ref?.workspacePath ?: ref?.name ?: "image-$imageIndex"
            val diag = ImagePayloadValidator.Diagnostic(
                messageIndex, imageIndex,
                ImagePayloadValidator.sha256(path.toByteArray()).take(16),
                "providerInvalidImage input=${slot.inputIndex} content=${slot.contentIndex}",
                0, image.mime)
            val placeholder =
                "[Corrupt image omitted after provider rejection: ${diag.render()}]"
            val out = messages.mapIndexed { index, item ->
                if (index != messageIndex) item else item.copy(
                    text = listOf(item.text, placeholder)
                        .filter { it.isNotBlank() }.joinToString("\n"),
                    imageData = item.imageData.filterIndexed { i, _ -> i != imageIndex })
            }
            return out to diag
        }
    }
    return null
}
