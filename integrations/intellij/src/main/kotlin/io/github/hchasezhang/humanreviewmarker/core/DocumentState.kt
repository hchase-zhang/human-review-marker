package io.github.hchasezhang.humanreviewmarker.core

private val LINE_BREAK_PATTERN = Regex("\\r\\n|\\r")
private const val MAX_LCS_MATRIX_CELLS = 1_000_000

/**
 * Normalizes the parts of text that differ between a buffer and its file on
 * disk without changing the reviewed content: a leading byte order mark and
 * line ending styles.
 */
fun normalizeTextForComparison(text: String): String {
    val withoutBom = if (text.startsWith('\uFEFF')) text.substring(1) else text
    return withoutBom.replace(LINE_BREAK_PATTERN, "\n")
}

/**
 * A document is clean only when the editor has no unsaved changes and the
 * buffer content matches the persisted source file after normalization.
 */
fun resolveDocumentState(isDirty: Boolean, bufferText: String, sourceText: String): DocumentState {
    if (isDirty) {
        return DocumentState.DIRTY
    }
    return if (normalizeTextForComparison(bufferText) == normalizeTextForComparison(sourceText)) {
        DocumentState.CLEAN
    } else {
        DocumentState.DIRTY
    }
}

/** Splits source file text into the same line array an editor document exposes. */
fun splitSourceTextLines(sourceText: String): List<String> {
    return normalizeTextForComparison(sourceText).split('\n')
}

private enum class LineDiffKind {
    KEEP,
    INSERT,
    DELETE,
}

private data class LineDiffOperation(val kind: LineDiffKind, val line: String)

/**
 * Computes whole-line text changes that transform `beforeLines` into
 * `afterLines`. Both lists are line arrays without line endings, matching
 * `splitSourceTextLines` and document line text. Adjacent non-matching lines
 * are grouped into a single replacement hunk, and very large differing regions
 * fall back to one replacement hunk so the diff stays bounded in time and
 * memory.
 */
fun computeLineChanges(beforeLines: List<String>, afterLines: List<String>): List<TextChange> {
    val minimumLength = minOf(beforeLines.size, afterLines.size)
    var prefixLength = 0
    while (prefixLength < minimumLength && beforeLines[prefixLength] == afterLines[prefixLength]) {
        prefixLength += 1
    }

    var suffixLength = 0
    while (
        suffixLength < minimumLength - prefixLength &&
        beforeLines[beforeLines.size - 1 - suffixLength] == afterLines[afterLines.size - 1 - suffixLength]
    ) {
        suffixLength += 1
    }

    val beforeMiddle = beforeLines.subList(prefixLength, beforeLines.size - suffixLength)
    val afterMiddle = afterLines.subList(prefixLength, afterLines.size - suffixLength)
    val operations = diffMiddleLineOperations(beforeMiddle, afterMiddle)

    val changes = mutableListOf<TextChange>()
    var nextBeforeLine = prefixLength
    var hunkStartLine = prefixLength
    var removedCount = 0
    val insertedLines = mutableListOf<String>()

    fun flushHunk() {
        if (removedCount == 0 && insertedLines.isEmpty()) {
            return
        }
        val insertedText = if (insertedLines.isEmpty()) {
            ""
        } else {
            insertedLines.joinToString(separator = "\n", postfix = "\n")
        }
        changes.add(
            TextChange(
                startLine = hunkStartLine,
                startCharacter = 0,
                endLine = hunkStartLine + removedCount,
                endCharacter = 0,
                text = insertedText,
            ),
        )
        removedCount = 0
        insertedLines.clear()
    }

    for (operation in operations) {
        when (operation.kind) {
            LineDiffKind.KEEP -> {
                flushHunk()
                nextBeforeLine += 1
                hunkStartLine = nextBeforeLine
            }
            LineDiffKind.DELETE -> {
                removedCount += 1
                nextBeforeLine += 1
            }
            LineDiffKind.INSERT -> insertedLines.add(operation.line)
        }
    }
    flushHunk()

    return changes
}

private fun diffMiddleLineOperations(
    beforeMiddle: List<String>,
    afterMiddle: List<String>,
): List<LineDiffOperation> {
    val beforeCount = beforeMiddle.size
    val afterCount = afterMiddle.size
    if (beforeCount == 0) {
        return afterMiddle.map { LineDiffOperation(LineDiffKind.INSERT, it) }
    }
    if (afterCount == 0) {
        return beforeMiddle.map { LineDiffOperation(LineDiffKind.DELETE, it) }
    }
    if (beforeCount.toLong() * afterCount > MAX_LCS_MATRIX_CELLS) {
        return beforeMiddle.map { LineDiffOperation(LineDiffKind.DELETE, it) } +
            afterMiddle.map { LineDiffOperation(LineDiffKind.INSERT, it) }
    }

    val rowWidth = afterCount + 1
    val lcsLengths = IntArray((beforeCount + 1) * rowWidth)
    for (beforeIndex in beforeCount - 1 downTo 0) {
        for (afterIndex in afterCount - 1 downTo 0) {
            lcsLengths[beforeIndex * rowWidth + afterIndex] =
                if (beforeMiddle[beforeIndex] == afterMiddle[afterIndex]) {
                    lcsLengths[(beforeIndex + 1) * rowWidth + (afterIndex + 1)] + 1
                } else {
                    maxOf(
                        lcsLengths[(beforeIndex + 1) * rowWidth + afterIndex],
                        lcsLengths[beforeIndex * rowWidth + (afterIndex + 1)],
                    )
                }
        }
    }

    val operations = mutableListOf<LineDiffOperation>()
    var beforeIndex = 0
    var afterIndex = 0
    while (beforeIndex < beforeCount || afterIndex < afterCount) {
        if (
            beforeIndex < beforeCount &&
            afterIndex < afterCount &&
            beforeMiddle[beforeIndex] == afterMiddle[afterIndex]
        ) {
            operations.add(LineDiffOperation(LineDiffKind.KEEP, beforeMiddle[beforeIndex]))
            beforeIndex += 1
            afterIndex += 1
        } else if (
            beforeIndex < beforeCount &&
            (afterIndex == afterCount ||
                lcsLengths[(beforeIndex + 1) * rowWidth + afterIndex] >=
                lcsLengths[beforeIndex * rowWidth + (afterIndex + 1)])
        ) {
            operations.add(LineDiffOperation(LineDiffKind.DELETE, beforeMiddle[beforeIndex]))
            beforeIndex += 1
        } else {
            operations.add(LineDiffOperation(LineDiffKind.INSERT, afterMiddle[afterIndex]))
            afterIndex += 1
        }
    }
    return operations
}
