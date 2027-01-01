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
        val epochBeforeClear = session.epochFor(key)
        session.clearDocument(key)
        assertNull(session.stateFor(key))
        assertTrue(session.revisionFor(key) > 0L)
        assertTrue(session.epochFor(key) > epochBeforeClear)
        assertSame(pending, session.pendingCommitFor(key))

        session.applyInitialDraft(key, emptyList(), lines, null) { emptyList() }
        assertTrue(session.revisionFor(key) > 0L)
    }

    @Test
    fun `applyInitialDraft uses only the explicit pending base snapshot`() {
        val lines = listOf("a", "b")
        val mapDraft = MarkDraft(
            marks = listOf(createMark("from-map", 0, 0, lines)),
            baseIds = setOf("from-map"),
            localIds = emptySet(),
        )
        val explicitDraft = MarkDraft(
            marks = listOf(createMark("explicit", 1, 1, lines)),
            baseIds = setOf("explicit"),
            localIds = emptySet(),
        )
        val session = DraftSession()
        session.enqueuePendingCommit(key, rootDirectory, "src/demo.ts", mapDraft, lines)
        val explicitPending = PendingMarkCommit(
            key = key,
            rootDirectory = rootDirectory,
            relativePath = "src/demo.ts",
            draft = explicitDraft,
            savedLines = lines,
        )

        val fromExplicit = session.applyInitialDraft(
            key,
            emptyList(),
            lines,
            explicitPending,
        ) { error("explicit pending draft must be used as base") }

        assertEquals(listOf("explicit"), fromExplicit.marks.map { it.id })

        val freshSession = DraftSession()
        freshSession.enqueuePendingCommit(key, rootDirectory, "src/demo.ts", mapDraft, lines)
        val fromBaseline = freshSession.applyInitialDraft(
            key,
            emptyList(),
            lines,
            null,
        ) { listOf(createMark("persisted", 0, 0, lines)) }

        assertEquals(listOf("persisted"), fromBaseline.marks.map { it.id })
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

    @Test
    fun `migrateRenamedPaths moves drafts states revisions and pending commits for nested paths`() {
        val session = DraftSession()
        val absoluteRoot = rootDirectory.toAbsolutePath()
        val renamedRelative = "src/sub/demo.ts"
        val siblingRelative = "src2/other.ts"
        val oldKey = absoluteRoot.resolve(renamedRelative).normalize().toString()
        val siblingKey = absoluteRoot.resolve(siblingRelative).normalize().toString()
        val newKey = absoluteRoot.resolve("lib/sub/demo.ts").normalize().toString()
        val lines = listOf("alpha", "beta")
        val renamedDraft = session.applyInitialDraft(oldKey, emptyList(), lines, null) {
            listOf(createMark("m1", 1, 1, lines))
        }
        session.setState(oldKey, DocumentState.DIRTY)
        session.applyInitialDraft(siblingKey, emptyList(), lines, null) {
            listOf(createMark("m2", 0, 0, lines))
        }
        session.setState(siblingKey, DocumentState.DIRTY)
        val siblingRevision = session.revisionFor(siblingKey)
        val pendingEntry = session.enqueuePendingCommit(
            oldKey,
            absoluteRoot,
            renamedRelative,
            renamedDraft,
            lines,
        )
        assertTrue(session.beginPendingRetry(oldKey, pendingEntry))
        assertEquals(1, session.finishPendingRetryFailure(oldKey, pendingEntry))
        assertTrue(session.beginPendingRetry(oldKey, pendingEntry))
        assertEquals(2, session.finishPendingRetryFailure(oldKey, pendingEntry))

        val migrations = session.migrateRenamedPaths(
            DraftPathRename(
                oldRootDirectory = absoluteRoot,
                oldRelativePath = "src",
                newRootDirectory = absoluteRoot,
                newRelativePath = "lib",
            ),
        )

        assertNull(session.draftFor(oldKey))
        assertNull(session.stateFor(oldKey))
        assertEquals(0L, session.revisionFor(oldKey))
        assertNull(session.pendingCommitFor(oldKey))
        assertEquals(renamedDraft, session.draftFor(newKey))
        assertEquals(DocumentState.DIRTY, session.stateFor(newKey))
        assertTrue(session.revisionFor(newKey) > 0L)
        val migratedPending = session.pendingCommitFor(newKey)
        assertNotNull(migratedPending)
        assertEquals(absoluteRoot, migratedPending!!.rootDirectory)
        assertEquals("lib/sub/demo.ts", migratedPending.relativePath)
        assertEquals(renamedDraft, migratedPending.draft)
        assertEquals(2, migratedPending.retryCount)
        assertEquals(1, migrations.size)
        assertEquals(oldKey, migrations.single().previousKey)
        assertSame(migratedPending, migrations.single().newEntry)
        assertNull(migrations.single().displacedKey)
        assertSame(pendingEntry.draft, migratedPending.draft)
        assertEquals(siblingRevision, session.revisionFor(siblingKey))
        assertNotNull(session.draftFor(siblingKey))
    }

    @Test
    fun `migrateRenamedPaths redirects pending commits across content roots`() {
        val session = DraftSession()
        val oldRoot = Paths.get("root-a").toAbsolutePath()
        val newRoot = Paths.get("root-b").toAbsolutePath()
        val oldKey = oldRoot.resolve("src/demo.ts").normalize().toString()
        val lines = listOf("alpha")
        val draft = session.applyInitialDraft(oldKey, emptyList(), lines, null) {
            listOf(createMark("m1", 0, 0, lines))
        }
        session.setState(oldKey, DocumentState.DIRTY)
        session.enqueuePendingCommit(oldKey, oldRoot, "src/demo.ts", draft, lines)

        val migrations = session.migrateRenamedPaths(
            DraftPathRename(
                oldRootDirectory = oldRoot,
                oldRelativePath = "src/demo.ts",
                newRootDirectory = newRoot,
                newRelativePath = "moved/demo.ts",
            ),
        )

        val newKey = newRoot.resolve("moved/demo.ts").normalize().toString()
        assertNull(session.draftFor(oldKey))
        assertEquals(draft, session.draftFor(newKey))
        assertNull(session.pendingCommitFor(oldKey))
        val migratedPending = session.pendingCommitFor(newKey)
        assertNotNull(migratedPending)
        assertEquals(newRoot, migratedPending!!.rootDirectory)
        assertEquals("moved/demo.ts", migratedPending.relativePath)
        assertSame(migratedPending, migrations.single().newEntry)
    }

    @Test
    fun `case-only file and directory renames migrate all session state by POSIX strings`() {
        val session = DraftSession()
        val root = Paths.get("case-root").toAbsolutePath().normalize()
        val oldFileKey = root.resolve("src/dir/a.ts").toString()
        val newFileKey = root.resolve("SRC/Dir/a.ts").toString()
        val siblingKey = root.resolve("src/dir-sibling/Ab.ts").toString()
        val lines = listOf("alpha", "beta")
        val draft = session.applyInitialDraft(oldFileKey, emptyList(), lines, null) {
            listOf(createMark("m1", 1, 1, lines))
        }
        session.applyMarkCommand(oldFileKey, lines, 0, 0, MarkState.QUESTION, fixedContext("local-1"))
        session.setState(oldFileKey, DocumentState.DIRTY)
        session.applyInitialDraft(siblingKey, emptyList(), lines, null) { emptyList() }
        val revisionBefore = session.revisionFor(oldFileKey)
        val epochBefore = session.epochFor(oldFileKey)
        val pending = session.enqueuePendingCommit(oldFileKey, root, "src/dir/a.ts", draft, lines)

        val mappedDirect = mapAbsoluteKeyUnderRename(
            key = oldFileKey,
            oldBase = root.resolve("src/dir/a.ts"),
            newBase = root.resolve("src/dir/A.ts"),
        )
        assertEquals(root.resolve("src/dir/A.ts").toString(), mappedDirect)

        val migrations = session.migrateRenamedPaths(
            DraftPathRename(
                oldRootDirectory = root,
                oldRelativePath = "src/dir",
                newRootDirectory = root,
                newRelativePath = "SRC/Dir",
            ),
        )

        assertNull(session.draftFor(oldFileKey))
        assertNull(session.stateFor(oldFileKey))
        assertNull(session.pendingCommitFor(oldFileKey))
        assertNull(session.draftFor(root.resolve("SRC/dir/a.ts").toString()))
        val migratedDraft = session.draftFor(newFileKey)
        assertNotNull(migratedDraft)
        assertEquals(setOf("m1"), migratedDraft!!.baseIds)
        assertEquals(setOf("local-1"), migratedDraft.localIds)
        assertEquals(DocumentState.DIRTY, session.stateFor(newFileKey))
        assertEquals(revisionBefore, session.revisionFor(newFileKey))
        assertEquals(epochBefore, session.epochFor(newFileKey))
        val migratedPending = session.pendingCommitFor(newFileKey)
        assertNotNull(migratedPending)
        assertEquals("SRC/Dir/a.ts", migratedPending!!.relativePath)
        assertSame(migrations.single().newEntry, migratedPending)
        assertEquals("src/dir/a.ts", pending.relativePath)
        assertNotNull(session.draftFor(siblingKey))
        assertEquals(0L, session.epochFor(oldFileKey))
    }

    @Test
    fun `identical case-sensitive path strings do not migrate`() {
        val session = DraftSession()
        val root = Paths.get("same-root").toAbsolutePath().normalize()
        val key = root.resolve("src/a.ts").toString()
        val lines = listOf("alpha")
        session.applyInitialDraft(key, emptyList(), lines, null) { emptyList() }
        val revisionBefore = session.revisionFor(key)

        val migrations = session.migrateRenamedPaths(
            DraftPathRename(
                oldRootDirectory = root,
                oldRelativePath = "src/a.ts",
                newRootDirectory = root,
                newRelativePath = "src/a.ts",
            ),
        )

        assertTrue(migrations.isEmpty())
        assertEquals(revisionBefore, session.revisionFor(key))
        assertNotNull(session.draftFor(key))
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
