package io.github.hchasezhang.humanreviewmarker.editor

import io.github.hchasezhang.humanreviewmarker.core.LinePosition
import io.github.hchasezhang.humanreviewmarker.core.TextChange

/**
 * Builds a pre-change text change from the pre-change start position and the
 * removed/inserted fragments. Line breaks follow the same rules as the core
 * change logic: `\n`, `\r\n`, and `\r` each advance one line.
 */
fun textChangeFromFragments(
    startPosition: LinePosition,
    oldFragment: String,
    newFragment: String,
): TextChange {
    val endPosition = advanceLinePosition(startPosition, oldFragment)
    return TextChange(
        startLine = startPosition.line,
        startCharacter = startPosition.character,
        endLine = endPosition.line,
        endCharacter = endPosition.character,
        text = newFragment,
    )
}

internal fun advanceLinePosition(start: LinePosition, text: String): LinePosition {
    var line = start.line
    var character = start.character
    var index = 0
    while (index < text.length) {
        val current = text[index]
        if (current == '\r') {
            line += 1
            character = 0
            if (index + 1 < text.length && text[index + 1] == '\n') {
                index += 1
            }
        } else if (current == '\n') {
            line += 1
            character = 0
        } else {
            character += 1
        }
        index += 1
    }
    return LinePosition(line, character)
}
