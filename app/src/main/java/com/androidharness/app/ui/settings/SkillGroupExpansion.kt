package com.androidharness.app.ui.settings

internal enum class SkillSelectionAction { ENABLE, DISABLE, MOVE, DELETE }

/** Two actions per row so labels never squeeze into vertical text. */
internal val skillSelectionToolbarRows: List<List<SkillSelectionAction>> = listOf(
    listOf(SkillSelectionAction.ENABLE, SkillSelectionAction.DISABLE),
    listOf(SkillSelectionAction.MOVE, SkillSelectionAction.DELETE),
)

/**
 * Session-only expansion state for Skills groups.
 *
 * Groups start closed for every source. Search temporarily reveals matching
 * groups without changing the user's normal expanded set, except that an
 * explicit expand or collapse during search is remembered after clearing it.
 */
internal data class SkillGroupExpansion(
    val expandedGroups: Set<String> = emptySet(),
    val searchCollapsedGroups: Set<String> = emptySet(),
) {
    fun isExpanded(key: String, searching: Boolean): Boolean =
        if (searching) key !in searchCollapsedGroups else key in expandedGroups

    fun toggle(key: String, searching: Boolean): SkillGroupExpansion =
        if (!searching) {
            copy(
                expandedGroups = if (key in expandedGroups) expandedGroups - key else expandedGroups + key,
            )
        } else if (key in searchCollapsedGroups) {
            copy(
                expandedGroups = expandedGroups + key,
                searchCollapsedGroups = searchCollapsedGroups - key,
            )
        } else {
            copy(
                expandedGroups = expandedGroups - key,
                searchCollapsedGroups = searchCollapsedGroups + key,
            )
        }

    fun resetSearchCollapse(): SkillGroupExpansion =
        if (searchCollapsedGroups.isEmpty()) this else copy(searchCollapsedGroups = emptySet())
}
