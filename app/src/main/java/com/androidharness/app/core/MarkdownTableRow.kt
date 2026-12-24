package com.androidharness.app.core

/**
 * Splits one markdown table row into trimmed cells, honoring `\|` and
 * `\\` escapes and dropping the empty cells from leading/trailing pipes.
 * Shared by the chat table renderer and the speech-text flattener, which
 * carried identical copies.
 */

internal fun splitMarkdownTableRow(row: String): List<String> {
    val text = row.trim()
    val cells = mutableListOf<String>()
    val cell = StringBuilder()
    var index = 0
    var endsWithSeparator = false
    while (index < text.length) {
        val char = text[index]
        if (char == '\\' && index + 1 < text.length) {
            val next = text[index + 1]
            if (next == '|' || next == '\\') {
                cell.append(next)
                index += 2
                endsWithSeparator = false
                continue
            }
        }
        if (char == '|') {
            cells += cell.toString().trim()
            cell.clear()
            endsWithSeparator = true
        } else {
            cell.append(char)
            endsWithSeparator = false
        }
        index++
    }
    cells += cell.toString().trim()
    if (text.startsWith('|')) cells.removeAt(0)
    if (endsWithSeparator && cells.isNotEmpty()) cells.removeAt(cells.lastIndex)
    return cells
}
