package io.github.hchasezhang.humanreviewmarker.core

const val MARKS_FILE_VERSION = 1

/** IDE-neutral directory in the workspace folder that holds local review marks. */
const val MARKS_DIRECTORY = ".human-review-marker"

/** Workspace-folder-relative path of the marks file, using POSIX separators. */
const val MARKS_FILE_RELATIVE_PATH = "$MARKS_DIRECTORY/marks.json"

enum class MarkState(val value: String) {
    REVIEWED("reviewed"),
    QUESTION("question");

    companion object {
        fun fromValue(value: String?): MarkState? = entries.firstOrNull { it.value == value }
    }
}

enum class DocumentState(val value: String) {
    CLEAN("clean"),
    DIRTY("dirty"),
}

data class Mark(
    val id: String,
    val startLine: Int,
    val endLine: Int,
    val state: MarkState,
    val textHash: String,
    val markedAt: String,
)

data class FileMarks(
    val marks: List<Mark>,
)

data class MarksFile(
    val version: Int = MARKS_FILE_VERSION,
    val files: Map<String, FileMarks>,
)

/** A text replacement in pre-change document coordinates (0-based). */
data class TextChange(
    val startLine: Int,
    val startCharacter: Int,
    val endLine: Int,
    val endCharacter: Int,
    val text: String,
)

data class LinePosition(
    val line: Int,
    val character: Int,
)

data class Selection(
    val start: LinePosition,
    val end: LinePosition,
)

data class LineRange(
    val startLine: Int,
    val endLine: Int,
)

/** Timestamp and id source used by mark commands. */
data class MarkOperationContext(
    val now: String,
    val newId: () -> String,
)

/**
 * In-memory mark state for a dirty document. `baseIds` snapshots the ids that
 * existed in the persisted marks file when the draft was created, and
 * `localIds` records ids created locally while the document stayed dirty.
 */
data class MarkDraft(
    val marks: List<Mark>,
    val baseIds: Set<String>,
    val localIds: Set<String>,
)
