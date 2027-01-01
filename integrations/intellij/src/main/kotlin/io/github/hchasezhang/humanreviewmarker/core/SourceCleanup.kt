package io.github.hchasezhang.humanreviewmarker.core

data class OpenSourceDocumentSnapshot(
    val isDirty: Boolean,
    val bufferText: String,
    val sourceText: String,
)

data class StaleMarkCleanupInput(
    val relativePath: String,
    val hasMarks: Boolean,
    val document: OpenSourceDocumentSnapshot? = null,
)

fun isMarksStoragePath(relativePath: String): Boolean {
    return relativePath == MARKS_DIRECTORY || relativePath.startsWith("$MARKS_DIRECTORY/")
}

/** True when `filePath` equals `basePath` or is nested under that directory. */
fun isPathAtOrUnder(filePath: String, basePath: String): Boolean {
    return filePath == basePath || filePath.startsWith("$basePath/")
}

/** Returns the new path when `relativePath` equals or is nested under `oldRelativePath`. */
fun mapRelativePathUnderRename(
    relativePath: String,
    oldRelativePath: String,
    newRelativePath: String,
): String? {
    if (relativePath == oldRelativePath) {
        return newRelativePath
    }
    if (relativePath.startsWith("$oldRelativePath/")) {
        return "$newRelativePath/${relativePath.substring(oldRelativePath.length + 1)}"
    }
    return null
}

/**
 * Decides whether stale marks for a source file should be pruned in place after
 * the file changed on disk. Files without marks and marks storage files are
 * skipped; an open document must be clean so unsaved edits keep the marks
 * frozen until the document returns to the clean state.
 */
fun shouldPruneStaleMarks(input: StaleMarkCleanupInput): Boolean {
    if (isMarksStoragePath(input.relativePath) || !input.hasMarks) {
        return false
    }
    val document = input.document ?: return true
    return resolveDocumentState(document.isDirty, document.bufferText, document.sourceText) == DocumentState.CLEAN
}
