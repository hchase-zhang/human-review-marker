package io.github.hchasezhang.humanreviewmarker.core

/**
 * Merges an in-memory mark draft into the latest persisted marks when its
 * document is saved and returns to the clean state.
 *
 * Draft marks survive when their id still exists in the latest marks file or
 * was created locally during the dirty session; their line numbers come from
 * the draft and must match the saved source lines. Marks added by other IDEs
 * (ids in neither baseIds nor localIds) are kept when they still match the
 * saved source lines. Marks deleted elsewhere stay deleted, and marks whose
 * text was changed are dropped.
 */
fun mergeMarksOnSave(
    latestMarks: List<Mark>,
    draft: MarkDraft,
    savedLines: List<String>,
): List<Mark> {
    val latestIds = latestMarks.map { it.id }.toSet()
    val survivingDraftMarks = draft.marks.filter { mark ->
        mark.id in latestIds || mark.id in draft.localIds
    }
    val otherIdeMarks = latestMarks.filter { mark ->
        mark.id !in draft.baseIds && mark.id !in draft.localIds
    }
    val validMarks =
        validateMarksAgainstLines(survivingDraftMarks, savedLines) +
            validateMarksAgainstLines(otherIdeMarks, savedLines)
    return normalizeMarks(validMarks, savedLines)
}
