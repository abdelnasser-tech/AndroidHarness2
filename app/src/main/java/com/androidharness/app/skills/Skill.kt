package com.androidharness.app.skills

enum class SkillSource { BUNDLED, USER, PROJECT }

data class SkillMeta(
    val name: String,
    val description: String,
    val category: String,
    val source: SkillSource,
    val relativeDir: String,
    val enabled: Boolean,
    /** False when the skill says disable-model-invocation: only the user can run it, as /name. */
    val modelInvocable: Boolean = true,
    /** False when the skill says user-invocable: false: it is left out of the slash list. */
    val userInvocable: Boolean = true,
    /** Group folder path inside its layer, such as "medical" or "medical/usmle"; empty means Ungrouped. */
    val group: String = "",
    /** Other skills with this name in the same layer that lose to this one by the deterministic rule. */
    val duplicateCount: Int = 0,
)

/** One skill's full file as the settings screen shows it; [folder] is set when the skill has a real directory. */
data class SkillDocument(
    val meta: SkillMeta,
    val raw: String,
    val files: List<String>,
    val folder: String?,
)

data class SkillView(
    val name: String,
    val description: String,
    val category: String,
    val content: String,
    val source: SkillSource,
    val linkedFiles: List<String>,
)

data class ParsedSkill(
    val name: String,
    val description: String,
    val category: String,
    val body: String,
    val raw: String,
    /** Every top-level frontmatter field, such as allowed-tools, model or argument-hint. */
    val fields: Map<String, String> = emptyMap(),
) {
    val catalogDescription: String
        get() = if (description.length <= MAX_CATALOG_DESCRIPTION) description
        else description.take(MAX_CATALOG_DESCRIPTION - 3).trimEnd() + "..."

    companion object {
        const val MAX_CATALOG_DESCRIPTION = 80
        const val MAX_NAME = 64
        const val MAX_USER_CHARS = 20_000
        val NAME_REGEX = Regex("^[a-z0-9][a-z0-9-]{0,63}$")
    }
}

class SkillParseException(message: String) : Exception(message)


/** Display-only skill section. Folder groups win; otherwise frontmatter category groups the skill. */
data class SkillDisplayGroup(
    val key: String,
    val label: String,
    val isFolderGroup: Boolean,
    val members: List<SkillMeta>,
) {
    val enabledCount: Int get() = members.count { it.enabled }
    val totalCount: Int get() = members.size
}

/**
 * Groups skills for display in every layer without moving folders.
 * Workspace canonical skills stay top-level and group by category;
 * bundled skills do the same. A real folder group always takes
 * precedence over category metadata. Blank and general categories
 * are Ungrouped. Empty folder groups can be supplied for the user layer.
 */
fun skillDisplayGroups(
    members: List<SkillMeta>,
    emptyFolderGroups: List<String> = emptyList(),
): List<SkillDisplayGroup> {
    data class Bucket(val label: String, val folder: Boolean, val members: MutableList<SkillMeta> = mutableListOf())
    val buckets = linkedMapOf<String, Bucket>()
    fun bucket(key: String, label: String, folder: Boolean): Bucket =
        buckets.getOrPut(key) { Bucket(label, folder) }
    for (group in emptyFolderGroups) {
        if (group.isNotBlank()) bucket("folder:$group", group, true)
    }
    if (emptyFolderGroups.isNotEmpty()) bucket("", "", false)
    for (skill in members) {
        val folderGroup = skill.group.trim()
        val category = skill.category.trim()
        when {
            folderGroup.isNotEmpty() -> bucket("folder:$folderGroup", folderGroup, true).members += skill
            category.isNotEmpty() && !category.equals("general", true) ->
                bucket("category:${category.lowercase()}", category, false).members += skill
            else -> bucket("", "", false).members += skill
        }
    }
    return buckets.entries
        .map { (key, bucket) -> SkillDisplayGroup(key, bucket.label, bucket.folder, bucket.members.sortedBy { it.name.lowercase() }) }
        .sortedWith(compareBy({ it.key.isNotEmpty() }, { it.label.lowercase() }, { it.key }))
}
