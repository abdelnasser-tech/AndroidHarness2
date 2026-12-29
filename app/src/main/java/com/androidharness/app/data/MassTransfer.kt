package com.androidharness.app.data

import com.androidharness.app.skills.SkillParser
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Instant

/**
 * Mass export/import for skills, memories and worldbook.
 *
 * One JSON bundle per store. Import is always previewed first with counts,
 * then applied in one of three modes. Bundles never carry credentials:
 * skill support files with secret-looking names are excluded on export and
 * rejected on import, memory session ids are stripped, and no provider,
 * key or account data exists in any bundle schema.
 */
enum class MassImportMode { MERGE, REPLACE, SKIP_DUPLICATES }

data class MassPreview(
    val total: Int,
    val newCount: Int,
    val conflictCount: Int,
    val duplicateCount: Int,
    val invalidCount: Int,
    val conflicts: List<String> = emptyList(),
    val note: String = "",
)

data class MassResult(val imported: Int, val skipped: Int, val backup: String = "")

object MassTransfer {
    const val MAX_BUNDLE_CHARS = 8_000_000
    const val MAX_ITEMS = 5_000
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

    private val secretName = Regex(
        "(?i)(^|/)(\\.env[^/]*|credentials[^/]*|secrets?[^/]*|[^/]*\\.(key|pem|p12|keystore|jks)|id_rsa[^/]*|.*(api[_-]?key|access[_-]?token|password)[^/]*)$"
    )

    fun isSecretPath(path: String): Boolean = secretName.containsMatchIn(path.replace('\\', '/'))

    // ---- Skills ----

    @Serializable
    data class SkillEntry(
        val name: String,
        val source: String = "USER",
        val enabled: Boolean = true,
        val content: String,
        val files: Map<String, String> = emptyMap(),
        /** Group folder path such as "medical/usmle"; empty or missing (old bundles) means Ungrouped. */
        val group: String = "",
    )

    @Serializable
    data class SkillBundle(
        val format: String = "ah2-skills",
        val version: Int = 1,
        val exportedAt: String = "",
        val skills: List<SkillEntry> = emptyList(),
    )

    fun exportSkills(entries: List<SkillEntry>): String {
        val clean = entries.take(MAX_ITEMS).map { entry ->
            entry.copy(files = entry.files.filterKeys { !isSecretPath(it) && !BackupMediaPolicy.isMediaPath(it) }
                .mapValues { BackupMediaPolicy.stripEmbeddedMedia(it.value).text },
                content = BackupMediaPolicy.stripEmbeddedMedia(entry.content).text)
        }
        return json.encodeToString(SkillBundle(exportedAt = Instant.now().toString(), skills = clean)) + "\n"
    }

    /** Valid entries plus invalid count; secret files are dropped, never imported. */
    fun parseSkills(text: String): Pair<List<SkillEntry>, Int> {
        require(text.length <= MAX_BUNDLE_CHARS) { "Import file is larger than 8 MB" }
        val bundle = json.decodeFromString<SkillBundle>(text)
        require(bundle.format == "ah2-skills") { "Not an AH2 skills bundle" }
        var invalid = 0
        val seen = mutableSetOf<String>()
        val valid = bundle.skills.take(MAX_ITEMS).mapNotNull { entry ->
            val parsed = runCatching { SkillParser.validateUserContent(entry.content) }.getOrNull()
            val files = entry.files.filterKeys { path ->
                val clean = path.replace('\\', '/')
                !isSecretPath(clean) && !clean.contains("..") && !clean.startsWith("/") &&
                    clean.substringBefore('/') in setOf("references", "templates", "scripts", "assets") &&
                    clean.length <= 300
            }
            val group = normalizeSkillGroup(entry.group)
            when {
                parsed == null || parsed.name != entry.name || entry.name.contains('/') ||
                    entry.name.contains("..") || group == null ||
                    files.values.any { it.length > 512_000 } -> { invalid++; null }
                !seen.add(entry.name) -> { invalid++; null }
                else -> entry.copy(content = parsed.raw, files = files, group = group)
            }
        }
        if (bundle.skills.size > MAX_ITEMS) invalid += bundle.skills.size - MAX_ITEMS
        return valid to invalid
    }

    private val groupSegment = Regex("^[A-Za-z0-9][A-Za-z0-9 _-]{0,39}$")

    /** Same group rule as the skill store; null rejects the entry instead of writing outside the user layer. */
    fun normalizeSkillGroup(raw: String): String? {
        val cleaned = raw.trim().replace('\\', '/').trim('/')
        if (cleaned.isEmpty()) return ""
        val segments = cleaned.split('/').map { it.trim() }
        if (segments.size > 2 || segments.any { !groupSegment.matches(it) }) return null
        return segments.joinToString("/")
    }

    fun previewSkills(text: String, existingUser: Set<String>, shadowed: Set<String>): MassPreview {
        val (valid, invalid) = parseSkills(text)
        val conflicts = valid.filter { it.name in existingUser }.map { it.name }
        val shadow = valid.count { it.name in shadowed && it.name !in existingUser }
        val grouped = valid.count { it.group.isNotEmpty() }
        val groupNote = if (grouped > 0) " $grouped keep their group folder." else ""
        return MassPreview(
            total = valid.size + invalid,
            newCount = valid.size - conflicts.size,
            conflictCount = conflicts.size,
            duplicateCount = conflicts.size,
            invalidCount = invalid,
            conflicts = conflicts.take(20),
            note = (if (shadow > 0) "$shadow will shadow bundled/workspace skills of the same name. Replace only replaces your own skills." else "Replace only replaces your own skills.") + groupNote,
        )
    }

    // ---- Memories ----

    @Serializable
    data class MemoryBundle(
        val format: String = "ah2-memories",
        val version: Int = 1,
        val exportedAt: String = "",
        val memories: List<BackupMemory> = emptyList(),
    )

    fun exportMemories(memories: List<BackupMemory>): String =
        json.encodeToString(MemoryBundle(
            exportedAt = Instant.now().toString(),
            // Session ids are device-local history, not portable knowledge.
            memories = memories.take(MAX_ITEMS).map { it.copy(sourceSessionId = null) },
        )) + "\n"

    fun parseMemories(text: String): Pair<List<BackupMemory>, Int> {
        require(text.length <= MAX_BUNDLE_CHARS) { "Import file is larger than 8 MB" }
        // Accept a bare BackupMemory array too, as other backup tools emit.
        val raw = runCatching { json.decodeFromString<MemoryBundle>(text).also {
            require(it.format == "ah2-memories") { "Not an AH2 memories bundle" }
        }.memories }.getOrElse {
            runCatching { json.decodeFromString<List<BackupMemory>>(text) }
                .getOrElse { throw IllegalArgumentException("Not an AH2 memories bundle") }
        }
        var invalid = 0
        val valid = raw.take(MAX_ITEMS).mapNotNull { entry ->
            MemoryBackupMerge.normalize(entry.copy(sourceSessionId = null))
                .also { if (it == null) invalid++ }
        }
        if (raw.size > MAX_ITEMS) invalid += raw.size - MAX_ITEMS
        return valid to invalid
    }

    fun previewMemories(text: String, existingIds: Set<String>, existingFacts: Set<String>): MassPreview {
        val (valid, invalid) = parseMemories(text)
        val conflicts = valid.filter { it.id in existingIds }
        val duplicates = valid.count { it.id !in existingIds && MemoryMatch.key(it.text) in existingFacts }
        return MassPreview(
            total = valid.size + invalid,
            newCount = valid.size - conflicts.size - duplicates,
            conflictCount = conflicts.size,
            duplicateCount = conflicts.size + duplicates,
            invalidCount = invalid,
            conflicts = conflicts.map { it.text.take(60) }.take(20),
            note = "Project memories whose project is missing here import as global.",
        )
    }

    // ---- Worldbook ----

    fun exportWorldBook(book: WorldBook.Book, entryIds: Set<String>? = null): String {
        if (entryIds == null) return WorldBook.serialize(book)
        val entries = book.entries.filter { it.id in entryIds }
        val groupIds = entries.map { it.groupId }.toSet()
        return WorldBook.serialize(book.copy(
            groups = book.groups.filter { it.id in groupIds },
            entries = entries,
        ))
    }

    fun previewWorldBook(text: String, current: WorldBook.Book): MassPreview {
        require(text.length <= MAX_BUNDLE_CHARS) { "Import file is larger than 8 MB" }
        val imported = WorldBook.parse(text)
        val existing = current.entries.map { it.id }.toSet()
        val conflicts = imported.entries.filter { it.id in existing }.map { it.id }
        return MassPreview(
            total = imported.entries.size,
            newCount = imported.entries.size - conflicts.size,
            conflictCount = conflicts.size,
            duplicateCount = conflicts.size,
            invalidCount = 0,
            conflicts = conflicts.take(20),
            note = "${imported.groups.size} groups in file.",
        )
    }

    /** Pure book transform; caller saves atomically with its timestamped backup. */
    fun applyWorldBook(current: WorldBook.Book, text: String, mode: MassImportMode): Pair<WorldBook.Book, MassResult> {
        val imported = WorldBook.parse(text)
        val existing = current.entries.map { it.id }.toSet()
        return when (mode) {
            // Replace bypasses merge/upsert, so migrate names here:
            // imported doctrine and poor-but-valid titles (generic
            // label, fallback, truncated label) get generated
            // descriptive names on import, originals preserved.
            MassImportMode.REPLACE ->
                WorldBook.migrateNames(imported, regeneratePoorNames = true) to
                MassResult(imported.entries.size, 0)
            MassImportMode.MERGE -> WorldBook.merge(current, imported) to MassResult(imported.entries.size, 0)
            MassImportMode.SKIP_DUPLICATES -> {
                val fresh = imported.copy(entries = imported.entries.filter { it.id !in existing })
                WorldBook.merge(current, fresh) to
                    MassResult(fresh.entries.size, imported.entries.size - fresh.entries.size)
            }
        }
    }
}
