package io.github.hchasezhang.humanreviewmarker.core

fun createMarkDraft(baselineMarks: List<Mark>): MarkDraft {
    return MarkDraft(
        marks = baselineMarks.map { it.copy() },
        baseIds = baselineMarks.map { it.id }.toSet(),
        localIds = emptySet(),
    )
}

fun createMarkDraftWithChanges(
    baselineMarks: List<Mark>,
    changes: List<TextChange>,
    linesAfter: List<String>,
): MarkDraft {
    return applyDraftChanges(createMarkDraft(baselineMarks), changes, linesAfter)
}

fun applyDraftChanges(
    draft: MarkDraft,
    changes: List<TextChange>,
    linesAfter: List<String>,
): MarkDraft {
    return MarkDraft(
        marks = applyTextChangesToMarks(draft.marks, changes, linesAfter),
        baseIds = draft.baseIds,
        localIds = draft.localIds,
    )
}

fun markRangeInDraft(
    draft: MarkDraft,
    lines: List<String>,
    startLine: Int,
    endLine: Int,
    state: MarkState,
    context: MarkOperationContext,
): MarkDraft {
    val marks = applyMarkState(draft.marks, lines, startLine, endLine, state, context)
    return withRecordedLocalIds(draft, marks)
}

fun clearRangeInDraft(
    draft: MarkDraft,
    lines: List<String>,
    startLine: Int,
    endLine: Int,
    newId: () -> String,
): MarkDraft {
    val marks = clearMarksInRange(draft.marks, lines, startLine, endLine, newId)
    return withRecordedLocalIds(draft, marks)
}

fun clearAllInDraft(draft: MarkDraft): MarkDraft {
    return MarkDraft(
        marks = emptyList(),
        baseIds = draft.baseIds,
        localIds = draft.localIds,
    )
}

private fun withRecordedLocalIds(draft: MarkDraft, marks: List<Mark>): MarkDraft {
    val previousIds = draft.marks.map { it.id }.toSet()
    val newIds = marks.filter { it.id !in previousIds }.map { it.id }
    if (newIds.isEmpty()) {
        return draft.copy(marks = marks)
    }
    return draft.copy(marks = marks, localIds = draft.localIds + newIds)
}
