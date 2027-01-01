package io.github.hchasezhang.humanreviewmarker.core

private fun countNewlines(text: String): Int {
    var count = 0
    var index = 0
    while (index < text.length) {
        val char = text[index]
        if (char == '\r') {
            count += 1
            if (index + 1 < text.length && text[index + 1] == '\n') {
                index += 1
            }
        } else if (char == '\n') {
            count += 1
        }
        index += 1
    }
    return count
}

private fun startsWithNewline(text: String): Boolean {
    val first = text.firstOrNull() ?: return false
    return first == '\n' || first == '\r'
}

private fun endsWithNewline(text: String): Boolean {
    val last = text.lastOrNull() ?: return false
    return last == '\n' || last == '\r'
}

/**
 * Apply document edits to marks.
 *
 * `changes` are interpreted against the document state before the batch of
 * edits; they are sorted and applied from the end of the document towards the
 * start. Edits entirely above or below a mark shift its line range; whole-line
 * insertions next to a mark keep the mark pointing at the same lines; any edit
 * touching a marked line removes the mark except boundary cases where the
 * marked lines remain intact. After the geometric transform, every surviving
 * mark is verified against `linesAfter` using its stored text hash.
 */
fun applyTextChangesToMarks(
    marks: List<Mark>,
    changes: List<TextChange>,
    linesAfter: List<String>,
): List<Mark> {
    if (changes.isEmpty()) {
        return marks.map { it.copy() }
    }

    val sortedChanges = changes.sortedWith(
        compareByDescending<TextChange> { it.startLine }
            .thenByDescending { it.startCharacter }
            .thenByDescending { it.endLine }
            .thenByDescending { it.endCharacter },
    )
    var current = marks.map { it.copy() }

    for (change in sortedChanges) {
        current = current.mapNotNull { transformMark(it, change) }
    }

    return current
        .filter { mark ->
            mark.startLine >= 0 &&
                mark.endLine >= mark.startLine &&
                mark.endLine < linesAfter.size &&
                hashMarkedLines(linesAfter, mark.startLine, mark.endLine) == mark.textHash
        }
        .sortedBy { it.startLine }
}

private fun shiftMark(mark: Mark, lineDelta: Int): Mark {
    if (lineDelta == 0) {
        return mark
    }
    return mark.copy(startLine = mark.startLine + lineDelta, endLine = mark.endLine + lineDelta)
}

private fun transformMark(mark: Mark, change: TextChange): Mark? {
    val changeStartLine = change.startLine
    val changeStartCharacter = change.startCharacter
    val changeEndLine = change.endLine
    val changeEndCharacter = change.endCharacter
    val text = change.text
    val markStartLine = mark.startLine
    val markEndLine = mark.endLine
    val newlineCount = countNewlines(text)
    val lineDelta = newlineCount - (changeEndLine - changeStartLine)

    // Pure insertion at (changeStartLine, changeStartCharacter).
    if (changeStartLine == changeEndLine && changeStartCharacter == changeEndCharacter) {
        if (text.isEmpty()) {
            return mark
        }
        if (changeStartLine < markStartLine) {
            return shiftMark(mark, newlineCount)
        }
        if (changeStartLine > markEndLine) {
            return mark
        }
        if (changeStartLine == markEndLine) {
            // Inserting whole lines before the first (or only) marked line.
            if (changeStartLine == markStartLine && changeStartCharacter == 0 && endsWithNewline(text)) {
                return shiftMark(mark, newlineCount)
            }
            // Inserting new lines after the last marked line (at end of line).
            // If the insertion actually splits the marked line in the middle,
            // hash verification below removes the mark.
            if (startsWithNewline(text)) {
                return mark
            }
            return null
        }
        // markStartLine <= changeStartLine < markEndLine: insertion inside the marked block.
        if (changeStartLine == markStartLine && changeStartCharacter == 0 && endsWithNewline(text)) {
            return shiftMark(mark, newlineCount)
        }
        return null
    }

    // A non-empty range is replaced.
    if (changeStartLine < markStartLine) {
        if (changeEndLine < markStartLine) {
            return shiftMark(mark, lineDelta)
        }
        if (changeEndLine == markStartLine && changeEndCharacter == 0) {
            val keepsMarkedLineIntact =
                endsWithNewline(text) || (text.isEmpty() && changeStartCharacter == 0)
            if (keepsMarkedLineIntact) {
                return shiftMark(mark, lineDelta)
            }
        }
        return null
    }

    if (changeStartLine > markEndLine) {
        return mark
    }

    // The replacement range starts on a marked line.
    if (changeStartLine == markEndLine && changeEndLine > markEndLine && startsWithNewline(text)) {
        // Could be replacing the line break after the marked line while keeping
        // its content intact; hash verification decides.
        return mark
    }
    return null
}
