package com.androidharness.app.ui

/** Pure selection decisions shared by the drawer UI and unit tests. */
internal object ChatSelectionPolicy {
    fun toggle(selected: Set<String>, id: String): Set<String> =
        if (id in selected) selected - id else selected + id

    /** Select-all adds only the visible/selectable chats; tapping again clears the whole selection. */
    fun selectAllOrClear(selected: Set<String>, selectable: Set<String>): Set<String> =
        if (selectable.isNotEmpty() && selected.containsAll(selectable)) emptySet() else selected + selectable

    /** Bulk pin/archive turns the flag on unless every selected chat already has it. */
    fun bulkFlagTarget(selected: Set<String>, flagged: Set<String>): Boolean =
        selected.isNotEmpty() && !selected.all { it in flagged }

    /**
     * A bulk workspace move is only supported for ordinary Code chats. Project chats
     * inherit their project's workspace selection, so moving one independently would
     * desynchronize it from the project; plain Chat chats have no workspace to move.
     */
    fun canMoveToWorkspace(chatOnly: Boolean, workProjectIds: Collection<String?>): Boolean =
        !chatOnly && workProjectIds.isNotEmpty() && workProjectIds.all { it == null }
}
