package io.github.hchasezhang.humanreviewmarker.core

/**
 * Convert a text selection into an inclusive range of whole lines.
 *
 * Returns null for an empty selection (cursor without selected text). A
 * selection that ends at column 0 of a later line does not include that
 * trailing line, matching the usual "select lines" behavior of editors.
 */
fun selectionToLineRange(selection: Selection): LineRange? {
    var start = selection.start
    var end = selection.end

    if (start.line > end.line || (start.line == end.line && start.character > end.character)) {
        val swapped = start
        start = end
        end = swapped
    }

    if (start.line == end.line && start.character == end.character) {
        return null
    }

    var endLine = end.line
    if (end.character == 0 && end.line > start.line) {
        endLine = end.line - 1
    }

    if (endLine < start.line) {
        return null
    }

    return LineRange(start.line, endLine)
}
