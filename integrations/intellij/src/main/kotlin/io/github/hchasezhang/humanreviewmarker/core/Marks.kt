package io.github.hchasezhang.humanreviewmarker.core

fun cloneMark(mark: Mark): Mark = mark.copy()

/**
 * Returns true when `marks` covers [startLine, endLine] without gaps using only
 * marks of `state`. Requires `marks` to be validated and sorted by `startLine`
 * (for example, the output of [normalizeMarks] or the persisted file parser);
 * an unsorted list can only miss a covered range, never report a false one.
 */
fun isRangeFullyCoveredByState(
    marks: List<Mark>,
    startLine: Int,
    endLine: Int,
    state: MarkState,
): Boolean {
    var cursor = startLine
    for (mark in marks) {
        if (mark.endLine < cursor) {
            continue
        }
        if (mark.startLine > endLine) {
            break
        }
        if (mark.startLine > cursor) {
            return false
        }
        if (mark.state != state) {
            return false
        }
        cursor = maxOf(cursor, mark.endLine + 1)
        if (cursor > endLine) {
            return true
        }
    }
    return false
}

/**
 * Sort marks and resolve overlaps defensively. Each separately created block
 * keeps its own id, range, and hash: adjacent marks of the same state are
 * intentionally NOT merged, so editing one block only invalidates that block.
 * Overlapping marks are resolved by keeping the mark that starts earlier and
 * trimming the overlapping head off the later one (recomputing its hash), or
 * dropping the later one when it is fully covered. Hashes of unchanged marks
 * are preserved so stale marks are never laundered into fresh hashes.
 */
fun normalizeMarks(marks: List<Mark>, lines: List<String>): List<Mark> {
    val valid = marks.filter { mark ->
        mark.startLine >= 0 && mark.endLine >= mark.startLine && mark.endLine < lines.size
    }
    val sorted = valid.sortedWith(compareBy({ it.startLine }, { it.endLine }))
    val result = mutableListOf<Mark>()

    for (mark in sorted) {
        val previous = result.lastOrNull()
        if (previous == null || mark.startLine > previous.endLine) {
            result.add(mark.copy())
            continue
        }

        val trimmedStart = previous.endLine + 1
        if (trimmedStart <= mark.endLine) {
            result.add(
                mark.copy(
                    startLine = trimmedStart,
                    textHash = hashMarkedLines(lines, trimmedStart, mark.endLine),
                ),
            )
        }
    }

    return result
}

private data class CroppedMarks(
    /** Marks outside the range plus the surviving left/right pieces inside it. */
    val pieces: List<Mark>,
    /** True when at least one mark intersected the range. */
    val intersected: Boolean,
)

/**
 * Crop every mark intersecting [startLine, endLine] so that the range itself
 * becomes unmarked. Marks completely outside the range are cloned unchanged and
 * keep their original id. Any piece that survives cropping is a new mark block
 * with a fresh id and a fresh hash for its new range; a mark spanning both
 * sides of the range is split into two marks with distinct fresh ids.
 */
private fun cropMarksAroundRange(
    marks: List<Mark>,
    lines: List<String>,
    startLine: Int,
    endLine: Int,
    newId: () -> String,
): CroppedMarks {
    val pieces = mutableListOf<Mark>()
    var intersected = false

    for (mark in marks) {
        if (mark.endLine < startLine || mark.startLine > endLine) {
            pieces.add(cloneMark(mark))
            continue
        }

        intersected = true
        val hasLeftPiece = mark.startLine < startLine
        val hasRightPiece = mark.endLine > endLine

        if (hasLeftPiece) {
            val leftEnd = startLine - 1
            pieces.add(
                mark.copy(
                    id = newId(),
                    endLine = leftEnd,
                    textHash = hashMarkedLines(lines, mark.startLine, leftEnd),
                ),
            )
        }

        if (hasRightPiece) {
            val rightStart = endLine + 1
            pieces.add(
                mark.copy(
                    id = newId(),
                    startLine = rightStart,
                    textHash = hashMarkedLines(lines, rightStart, mark.endLine),
                ),
            )
        }
    }

    return CroppedMarks(pieces, intersected)
}

/**
 * Mark a line range with `state`.
 *
 * Stale marks are dropped before applying the change; existing marks are never
 * refreshed. The whole range gets `state`, replacing or cropping marks of the
 * other state inside the range, while adjacent marks of the same state stay
 * separate blocks. Re-marking a range already entirely covered by `state` is a
 * no-op that preserves ids and timestamps and consumes no new ids.
 */
fun applyMarkState(
    marks: List<Mark>,
    lines: List<String>,
    startLine: Int,
    endLine: Int,
    state: MarkState,
    context: MarkOperationContext,
): List<Mark> {
    if (lines.isEmpty()) {
        return emptyList()
    }

    val validMarks = validateMarksAgainstLines(marks, lines)
    val start = maxOf(0, startLine)
    val end = minOf(lines.size - 1, endLine)
    if (start > end) {
        return validMarks
    }

    if (isRangeFullyCoveredByState(validMarks, start, end, state)) {
        return validMarks
    }

    val cropped = cropMarksAroundRange(validMarks, lines, start, end) { context.newId() }
    val pieces = cropped.pieces.toMutableList()
    pieces.add(
        Mark(
            id = context.newId(),
            startLine = start,
            endLine = end,
            state = state,
            textHash = hashMarkedLines(lines, start, end),
            markedAt = context.now,
        ),
    )

    return normalizeMarks(pieces, lines)
}

/**
 * Remove all marks of either state intersecting a line range. Marks fully
 * inside the range are deleted; marks extending outside are cropped and both
 * surviving pieces get fresh ids. Ranges with no intersecting marks return the
 * remaining valid marks unchanged and consume no new ids.
 */
fun clearMarksInRange(
    marks: List<Mark>,
    lines: List<String>,
    startLine: Int,
    endLine: Int,
    newId: () -> String,
): List<Mark> {
    if (lines.isEmpty()) {
        return emptyList()
    }

    val validMarks = validateMarksAgainstLines(marks, lines)
    val start = maxOf(0, startLine)
    val end = minOf(lines.size - 1, endLine)
    if (start > end) {
        return validMarks
    }

    val cropped = cropMarksAroundRange(validMarks, lines, start, end, newId)
    if (!cropped.intersected) {
        return validMarks
    }

    return normalizeMarks(cropped.pieces, lines)
}

/**
 * Keep only marks whose line range still exists and whose recorded text hash
 * matches the current document lines, preserving input order.
 */
fun validateMarksAgainstLines(marks: List<Mark>, lines: List<String>): List<Mark> {
    return marks
        .filter { mark ->
            mark.startLine >= 0 &&
                mark.endLine >= mark.startLine &&
                mark.endLine < lines.size &&
                hashMarkedLines(lines, mark.startLine, mark.endLine) == mark.textHash
        }
        .map { it.copy() }
}
