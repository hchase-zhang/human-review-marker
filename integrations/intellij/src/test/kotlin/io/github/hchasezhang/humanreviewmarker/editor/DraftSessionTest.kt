package io.github.hchasezhang.humanreviewmarker.editor

import io.github.hchasezhang.humanreviewmarker.core.DocumentState
import io.github.hchasezhang.humanreviewmarker.core.Mark
import io.github.hchasezhang.humanreviewmarker.core.MarkDraft
import io.github.hchasezhang.humanreviewmarker.core.MarkOperationContext
import io.github.hchasezhang.humanreviewmarker.core.MarkState
import io.github.hchasezhang.humanreviewmarker.core.TextChange
import io.github.hchasezhang.humanreviewmarker.core.computeLineChanges
import io.github.hchasezhang.humanreviewmarker.core.hashMarkedLines
import io.github.hchasezhang.humanreviewmarker.core.mergeMarksOnSave
import io.github.hchasezhang.humanreviewmarker.core.normalizeMarks
import io.github.hchasezhang.humanreviewmarker.core.validateMarksAgainstLines
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Paths

class DraftSessionTest {
    private val key = workspaceKey()
    private val rootDirectory = Paths.get("workspace")
    private val fixedNow = "2026-10-24T10:00:00Z"

    @Test
    fun `applyDocumentChange creates a draft from the persisted baseline and shifts marks`() {
        val session = DraftSession()
        val sourceLines = listOf("one", "two", "three")
        val baselineMark = createMark("m1", 2, 2, sourceLines)
        val linesAfter = listOf("zero", "one", "two", "three")
        val insertAtTop = TextChange(0, 0, 0, 0, "zero\n")

        val draft = session.applyDocumentChange(
            key,
            listOf(insertAtTop),
            linesAfter,
        ) { listOf(baselineMark) }

        assertNotNull(draft)
        assertEquals(1, draft!!.marks.size)
        assertEquals(3, draft.marks.single().startLine)
        assertEquals(3, draft.marks.single().endLine)
        assertEquals(baselineMark.id, draft.marks.single().id)
        assertEquals(setOf("m1"), draft.baseIds)
        assertTrue(draft.localIds.isEmpty())
    }

    @Test
    fun `applyDocumentChange updates an existing draft and preserves recorded ids`() {
        val session = DraftSession()
        val sourceLines = listOf("one", "two", "three")
        val baselineMark = createMark("m1", 2, 2, sourceLines)
        val afterFirstEdit = listOf("zero", "one", "two", "three")
        session.applyDocumentChange(
            key,
            listOf(TextChange(0, 0, 0, 0, "zero\n")),
            afterFirstEdit,
        ) { listOf(baselineMark) }
        val linesBeforeSecondEdit = afterFirstEdit

        val afterSecondEdit = listOf("zero", "zero", "one", "two", "three")
        val draft = session.applyDocumentChange(
            key,
            listOf(TextChange(0, 0, 0, 0, "zero\n")),
            afterSecondEdit,
        ) { error("baseline must not be consulted while a draft exists") }

        assertNotNull(draft)
        assertEquals(4, draft!!.marks.single().startLine)
        assertEquals(setOf("m1"), draft.baseIds)
        assertTrue(draft.localIds.isEmpty())
        assertEquals(linesBeforeSecondEdit.size + 1, draft.marks.single().endLine + 1)
    }

    @Test
    fun `applyDocumentChange continues from a pending commit when no active draft exists`() {
        val session = DraftSession()
        val savedLines = listOf("one", "two", "three")
        val pendingMark = createMark("m1", 2, 2, savedLines)
        val pendingDraft = MarkDraft(
            marks = listOf(pendingMark),
            baseIds = setOf("m1"),
            localIds = setOf("local-1"),
        )
        session.enqueuePendingCommit(key, rootDirectory, "src/demo.ts", pendingDraft, savedLines)

        val linesAfter = listOf("zero", "one", "two", "three")
        val draft = session.applyDocumentChange(
            key,
            listOf(TextChange(0, 0, 0, 0, "zero\n")),
            linesAfter,
        ) { error("persisted baseline must not be consulted while a pending commit exists") }

        assertNotNull(draft)
        assertEquals(3, draft!!.marks.single().startLine)
        assertEquals(setOf("m1"), draft.baseIds)
        assertEquals(setOf("local-1"), draft.localIds)
    }

    @Test
    fun `applyInitialDraft aligns a dirty buffer from whole-line diff`() {
        val session = DraftSession()
        val sourceLines = listOf("a", "b", "c")
        val bufferLines = listOf("new", "a", "b", "c")
        val baselineMark = createMark("m1", 1, 1, sourceLines)

        val draft = session.applyInitialDraft(
            key,
            computeLineChanges(sourceLines, bufferLines),
            bufferLines,
            null,
        ) { listOf(baselineMark) }

        assertEquals(2, draft.marks.single().startLine)
        assertEquals(2, draft.marks.single().endLine)
        assertEquals(createMark("m1", 2, 2, bufferLines), draft.marks.single())
        assertEquals(setOf("m1"), draft.baseIds)
        assertTrue(draft.localIds.isEmpty())
    }

    @Test
    fun `applyInitialDraft keeps an existing draft unchanged`() {
        val session = DraftSession()
        val lines = listOf("a", "b")
        val existing = session.applyInitialDraft(key, emptyList(), lines, null) {
            listOf(createMark("m1", 1, 1, lines))
        }

        val again = session.applyInitialDraft(
            key,
            computeLineChanges(lines, listOf("x", "a", "b")),
            listOf("x", "a", "b"),
            null,
        ) { error("baseline must not be consulted when a draft exists") }

        assertSame(existing, again)
    }

    @Test
    fun `applyInitialDraft continues from the pending commit draft saved lines`() {
        val session = DraftSession()
        val savedLines = listOf("a", "b")
        val pendingDraft = MarkDraft(
            marks = listOf(createMark("m1", 1, 1, savedLines)),
            baseIds = setOf("m1"),
            localIds = setOf("local-2"),
        )
        val pendingEntry = session.enqueuePendingCommit(
            key,
            rootDirectory,
            "src/demo.ts",
            pendingDraft,
            savedLines,
        )
        val bufferLines = listOf("x", "a", "b")

        val draft = session.applyInitialDraft(
            key,
            computeLineChanges(savedLines, bufferLines),
            bufferLines,
            pendingEntry,
        ) { error("persisted baseline must not be consulted while a pending commit exists") }

        assertEquals(2, draft.marks.single().startLine)
        assertEquals(setOf("m1"), draft.baseIds)
        assertEquals(setOf("local-2"), draft.localIds)
    }

    @Test
    fun `applyMarkCommand records new marks in localIds and keeps baseIds`() {
        val session = DraftSession()
        val lines = listOf("a", "b")
        session.applyInitialDraft(key, emptyList(), lines, null) {
            listOf(createMark("m1", 0, 0, lines))
        }

        val draft = session.applyMarkCommand(
            key,
            lines,
            1,
            1,
            MarkState.QUESTION,
            fixedContext("new-id"),
        )

        assertNotNull(draft)
        assertEquals(listOf("m1", "new-id"), draft!!.marks.map { it.id })
        assertEquals(setOf("m1"), draft.baseIds)
        assertEquals(setOf("new-id"), draft.localIds)
        assertEquals(fixedNow, draft.marks.last().markedAt)
    }

    @Test
    fun `applyClearCommand records fresh cropped ids in localIds`() {
        val session = DraftSession()
        val lines = listOf("a", "b", "c")
        session.applyInitialDraft(key, emptyList(), lines, null) {
            listOf(createMark("m1", 0, 2, lines))
        }
        val newIds = ArrayDeque(listOf("left", "right"))

        val draft = session.applyClearCommand(key, lines, 1, 1) { newIds.removeFirst() }

        assertNotNull(draft)
        assertEquals(listOf("left", "right"), draft!!.marks.map { it.id })
        assertEquals(listOf(0 to 0, 2 to 2), draft.marks.map { it.startLine to it.endLine })
        assertEquals(setOf("m1"), draft.baseIds)
        assertEquals(setOf("left", "right"), draft.localIds)
        assertEquals(2, validateMarksAgainstLines(draft.marks, lines).size)
    }

    @Test
    fun `applyClearAllCommand empties marks and keeps recorded ids`() {
        val session = DraftSession()
        val lines = listOf("a", "b")
        session.applyInitialDraft(key, emptyList(), lines, null) {
            listOf(createMark("m1", 0, 0, lines))
        }
        session.applyMarkCommand(key, lines, 1, 1, MarkState.REVIEWED, fixedContext("new-id"))

        val draft = session.applyClearAllCommand(key)

        assertNotNull(draft)
        assertTrue(draft!!.marks.isEmpty())
        assertEquals(setOf("m1"), draft.baseIds)
        assertEquals(setOf("new-id"), draft.localIds)
    }

    @Test
    fun `revisions track draft mutations but not state changes`() {
        val session = DraftSession()
        val lines = listOf("a", "b")
        val initialRevision = session.revisionFor(key)
        session.setState(key, DocumentState.DIRTY)
        session.setState(key, DocumentState.CLEAN)
        assertEquals(initialRevision, session.revisionFor(key))

        session.applyInitialDraft(key, emptyList(), lines, null) {
            listOf(createMark("m1", 0, 0, lines))
        }
        val afterDraft = session.revisionFor(key)
        assertTrue(afterDraft > initialRevision)

        session.applyMarkCommand(key, lines, 0, 0, MarkState.REVIEWED, fixedContext("noop"))
        assertEquals(afterDraft, session.revisionFor(key))

        session.discardDraft(key)
        assertTrue(session.revisionFor(key) > afterDraft)
    }

    @Test
    fun `discardDraft forgets the draft but keeps pending commits`() {
        val session = DraftSession()
        val lines = listOf("a")
        session.applyInitialDraft(key, emptyList(), lines, null) {
            listOf(createMark("m1", 0, 0, lines))
        }
        session.setState(key, DocumentState.DIRTY)
        val pending = session.enqueuePendingCommit(
            key,
            rootDirectory,
            "src/demo.ts",
            session.draftFor(key)!!,
            lines,
        )

        assertTrue(session.discardDraft(key))
        assertNull(session.draftFor(key))
        assertFalse(session.discardDraft(key))
        assertSame(pending, session.pendingCommitFor(key))

        session.setState(key, DocumentState.DIRTY)
        session.clearDocument(key)
        assertNull(session.stateFor(key))
        assertEquals(0L, session.revisionFor(key))
        assertSame(pending, session.pendingCommitFor(key))
    }

    @Test
    fun `pending commits are replaced and removed by identity`() {
        val session = DraftSession()
        val lines = listOf("a")
        val draft = MarkDraft(
            marks = listOf(createMark("m1", 0, 0, lines)),
            baseIds = setOf("m1"),
            localIds = emptySet(),
        )
        val first = session.enqueuePendingCommit(
            key,
            rootDirectory,
            "src/demo.ts",
            draft,
            lines,
        )
        val second = session.enqueuePendingCommit(
            key,
            rootDirectory,
            "src/demo.ts",
            draft,
            lines,
        )
        assertFalse(session.removePendingCommitIfSame(key, first))
        assertSame(second, session.pendingCommitFor(key))
        assertTrue(session.removePendingCommitIfSame(key, second))
        assertNull(session.pendingCommitFor(key))
    }

    @Test
    fun `marks removed by a saved edit cannot return after undoing the edit`() {
        val sourceLines = listOf("abc")
        val baselineMark = createMark("m1", 0, 0, sourceLines)
        val editLine = TextChange(0, 2, 0, 3, "d")
        val undoEdit = TextChange(0, 2, 0, 3, "c")
        val session = DraftSession()

        val draftAfterEdit = session.applyDocumentChange(
            key,
            listOf(editLine),
            listOf("abd"),
        ) { listOf(baselineMark) }
        assertTrue(draftAfterEdit!!.marks.isEmpty())

        val savedMarks = mergeMarksOnSave(listOf(baselineMark), draftAfterEdit, listOf("abd"))
        assertTrue(savedMarks.isEmpty())

        session.discardDraft(key)
        val draftAfterUndo = session.applyDocumentChange(
            key,
            listOf(undoEdit),
            listOf("abc"),
        ) { savedMarks }

        assertNotNull(draftAfterUndo)
        assertTrue(draftAfterUndo!!.marks.isEmpty())
        assertTrue(draftAfterUndo.baseIds.isEmpty())
        assertTrue(normalizeMarks(draftAfterUndo.marks, listOf("abc")).isEmpty())
    }

    private fun workspaceKey(): String = "workspace/src/demo.ts"

    private fun createMark(
        id: String,
        startLine: Int,
        endLine: Int,
        lines: List<String>,
        state: MarkState = MarkState.REVIEWED,
    ): Mark {
        return Mark(
            id = id,
            startLine = startLine,
            endLine = endLine,
            state = state,
            textHash = hashMarkedLines(lines, startLine, endLine),
            markedAt = fixedNow,
        )
    }

    private fun fixedContext(newId: String): MarkOperationContext {
        return MarkOperationContext(fixedNow) { newId }
    }
}
