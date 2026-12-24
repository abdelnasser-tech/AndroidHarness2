package com.androidharness.app.ui.settings

/**
 * Session-only expansion state for memory category/folder groups.
 *
 * Every group starts closed when the memory screen opens; tapping a group
 * header expands it and that choice is kept for the rest of the visit.
 * Search temporarily reveals matching groups without changing the user's
 * normal expanded set, except that an explicit expand or collapse during
 * search is remembered after clearing it. Mirrors [SkillGroupExpansion].
 */
internal data class MemoryGroupExpansion(
    val expandedGroups: Set<String> = emptySet(),
    val searchCollapsedGroups: Set<String> = emptySet(),
) {
    fun isExpanded(key: String, searching: Boolean): Boolean =
        if (searching) key !in searchCollapsedGroups else key in expandedGroups

    fun toggle(key: String, searching: Boolean): MemoryGroupExpansion =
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

    fun resetSearchCollapse(): MemoryGroupExpansion =
        if (searchCollapsedGroups.isEmpty()) this else copy(searchCollapsedGroups = emptySet())
}
