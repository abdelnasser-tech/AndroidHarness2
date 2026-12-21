package com.androidharness.app.data

import com.androidharness.app.agent.ContextHygiene
import com.androidharness.app.agent.FunctionalVision
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.ImageRef
import java.io.File

/**
 * Descriptions a configured Vision model wrote for saved images, kept
 * next to the images like the on-device OCR text in [ImageText], so a
 * chat never pays to describe the same picture twice and the text a
 * text-only main model received stays byte-identical across turns and
 * process death. One file per image-bearing message, keyed by the
 * saved image names in order; the first line records which model
 * wrote the description, so reuse never misattributes it after the
 * configured Vision model changes.
 */
class VisionDescriptions(private val imagesDir: File) {

    data class Cached(val model: String, val description: String)

    data class Result(
        val messages: List<ChatMessage>,
        /** A description, cached or fresh, replaced pixels somewhere. */
        val described: Boolean,
        /** Fresh description failures, for one caller notice. */
        val failures: List<String>,
    )

    /**
     * Cache file for [message], or null when its pixels are not exactly
     * its saved refs (attached context pictures, unresolved refs), in
     * which case a description must not be stored under these names.
     */
    internal fun cacheFile(message: ChatMessage): File? {
        if (message.images.isEmpty() || message.images.size != message.imageData.size) return null
        if (message.images.any { it.name != File(it.name).name || it.name.isBlank() }) return null
        val key = message.images.joinToString("__") { it.name }
        if (key.length > 200) return null
        return File(File(imagesDir, DIR), "$key.txt")
    }

    fun cached(message: ChatMessage): Cached? {
        val file = cacheFile(message) ?: return null
        if (!file.isFile) return null
        val raw = runCatching { file.readText() }.getOrNull() ?: return null
        val split = raw.indexOf('\n')
        if (split <= 0) return null
        val model = raw.substring(0, split).trim()
        val description = raw.substring(split + 1).trim()
        if (model.isEmpty() || description.isEmpty()) return null
        return Cached(model, description)
    }

    fun store(message: ChatMessage, model: String, description: String) {
        val file = cacheFile(message) ?: return
        val cleanModel = model.replace(Regex("\\s+"), " ").trim()
        val cleanDescription = description.trim()
        if (cleanModel.isEmpty() || cleanDescription.isEmpty()) return
        runCatching {
            file.parentFile?.mkdirs()
            // Write beside then rename, so a killed process cannot leave
            // a torn description that later turns would reuse as fact.
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(cleanModel + "\n" + cleanDescription)
            if (!tmp.renameTo(file)) {
                file.writeText(cleanModel + "\n" + cleanDescription)
                tmp.delete()
            }
        }
    }

    /** Drop every cached description that mentions [imageName]. */
    fun deleteFor(imageName: String) {
        if (imageName != File(imageName).name) return
        val dir = File(imagesDir, DIR)
        runCatching {
            dir.listFiles()?.forEach { file ->
                val names = file.name.removeSuffix(".txt").removeSuffix(".tmp").split("__")
                if (imageName in names) file.delete()
            }
        }
    }

    /**
     * Strip image pixels for a main model that cannot see them.
     * Cached descriptions are reused for every image message, however
     * old, so a message sliding out of the describe window keeps the
     * exact text it already had instead of flipping to OCR. Only
     * uncached messages among the most recent
     * [FunctionalVision.MAX_IMAGE_MESSAGES] are described fresh, one
     * call each so each description can be stored and reused on its
     * own; [describe] is null when no usable Vision model is
     * configured, and a failed call falls back to the OCR strip for
     * that message only. Everything else keeps the previous strip.
     */
    suspend fun strip(
        messages: List<ChatMessage>,
        ocrText: (ImageRef) -> String?,
        describe: (suspend (ChatMessage) -> Cached?)?,
    ): Result {
        val notes = HashMap<Int, String>()
        val failures = mutableListOf<String>()
        val uncachedRecent = FunctionalVision.select(messages)
            .filter { cached(it) == null }
        if (describe != null) {
            for (message in uncachedRecent) {
                try {
                    val fresh = describe(message)
                    if (fresh != null) {
                        store(message, fresh.model, fresh.description)
                        val index = messages.indexOfFirst { it === message }
                        if (index >= 0) notes[index] = note(fresh)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures += e.message?.take(160) ?: "unknown error"
                }
            }
        }
        var described = notes.isNotEmpty()
        val stripped = messages.mapIndexed { index, message ->
            if (message.imageData.isEmpty()) return@mapIndexed message
            val cachedNote = notes[index] ?: cached(message)?.let { described = true; note(it) }
            if (cachedNote != null) {
                ContextHygiene.stripImages(listOf(message), note = cachedNote).single()
            } else {
                ContextHygiene.stripImages(listOf(message), textFor = ocrText).single()
            }
        }
        return Result(stripped, described, failures)
    }

    companion object {
        const val DIR = "vision"

        /** The note a text-only model receives in place of the pixels. */
        fun note(cached: Cached): String =
            "[Attached image(s) described by the configured Vision model " +
                "(${cached.model}), because the main model cannot see images:\n" +
                cached.description + "]"
    }
}
