package io.github.hchasezhang.humanreviewmarker.editor

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileAttributes
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.RefreshQueue
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.builders.EmptyModuleFixtureBuilder
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import io.github.hchasezhang.humanreviewmarker.core.DocumentState
import io.github.hchasezhang.humanreviewmarker.core.FileMarks
import io.github.hchasezhang.humanreviewmarker.core.Mark
import io.github.hchasezhang.humanreviewmarker.core.MarkState
import io.github.hchasezhang.humanreviewmarker.core.MarksFile
import io.github.hchasezhang.humanreviewmarker.core.hashMarkedLines
import io.github.hchasezhang.humanreviewmarker.core.parseMarksFile
import io.github.hchasezhang.humanreviewmarker.core.serializeMarksFile
import io.github.hchasezhang.humanreviewmarker.core.splitSourceTextLines
import io.github.hchasezhang.humanreviewmarker.storage.MarksStorageAdapter
import io.github.hchasezhang.humanreviewmarker.storage.WorkspaceMarksStore
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ReviewMarkerControllerPlatformTest : BasePlatformTestCase() {
    private lateinit var rootDirectory: Path

    override fun setUp() {
        super.setUp()
        rootDirectory = Files.createTempDirectory("hrm-controller-test")
        val rootVirtualFile = refreshLocalPath(rootDirectory)
        val module = ModuleManager.getInstance(project).modules.first()
        ModuleRootModificationUtil.addContentRoot(module, rootVirtualFile)
    }

    override fun tearDown() {
        try {
            deleteRecursively(rootDirectory)
        } finally {
            super.tearDown()
        }
    }

    fun testSaveCommitRemovesChangedMarkAndUndoDoesNotRestoreIt() {
        val sourceText = "abc\ndef\n"
        writeSourceFile("src/app.ts", sourceText)
        val mark = createMark("mark-1", 0, 0, splitSourceTextLines(sourceText))
        writeMarksFile(mapOf("src/app.ts" to FileMarks(listOf(mark))))
        val file = refreshLocalPath(rootDirectory.resolve("src/app.ts"))
        val controller = ReviewMarkerController.getInstance(project)
        myFixture.openFileInEditor(file)
        val editor = myFixture.editor
        val document = editor.document
        waitForDocumentState(controller, file, DocumentState.CLEAN)

        runDocumentEdit { document.replaceString(0, 3, "abd") }
        waitFor {
            controller.hasDraftForTest(file) &&
                controller.draftMarksForTest(file)?.isEmpty() == true &&
                controller.documentStateForTest(file) == DocumentState.DIRTY
        }
        assertEquals(1, readMarksFile().files["src/app.ts"]?.marks?.size)

        runWriteAction { FileDocumentManager.getInstance().saveDocument(document) }
        waitFor {
            !controller.hasDraftForTest(file) &&
                readMarksFile().files["src/app.ts"] == null
        }
        assertTrue(readMarksFile().files.isEmpty())

        val reconcileCountBeforeUndo = controller.reconcileAppliedCountForTest()
        runDocumentEdit { document.replaceString(0, 3, "abc") }
        waitFor {
            controller.reconcileAppliedCountForTest() > reconcileCountBeforeUndo &&
                controller.hasDraftForTest(file) &&
                controller.draftMarksForTest(file)?.isEmpty() == true
        }
        assertTrue(readMarksFile().files.isEmpty())

        runWriteAction { FileDocumentManager.getInstance().saveDocument(document) }
        waitFor { !controller.hasDraftForTest(file) }
        assertTrue(readMarksFile().files.isEmpty())
    }

    fun testDirtyMarksStayInDraftAndCommitOnSave() {
        writeSourceFile("src/demo.ts", "alpha\nbeta\n")
        val file = refreshLocalPath(rootDirectory.resolve("src/demo.ts"))
        val controller = ReviewMarkerController.getInstance(project)
        myFixture.openFileInEditor(file)
        val editor = myFixture.editor
        val document = editor.document
        waitForDocumentState(controller, file, DocumentState.CLEAN)

        val reconcileCountBeforeEdit = controller.reconcileAppliedCountForTest()
        runDocumentEdit { document.insertString(0, "intro\n") }
        waitFor {
            controller.hasDraftForTest(file) &&
                controller.reconcileAppliedCountForTest() > reconcileCountBeforeEdit
        }

        selectLines(editor, 2, 2)
        controller.markSelection(editor, MarkState.REVIEWED)
        waitFor {
            controller.draftMarksForTest(file)?.singleOrNull()?.startLine == 2
        }
        assertTrue(readMarksFile().files.isEmpty())

        runWriteAction { FileDocumentManager.getInstance().saveDocument(document) }
        waitFor {
            !controller.hasDraftForTest(file) &&
                readMarksFile().files["src/demo.ts"]?.marks?.singleOrNull()?.startLine == 2
        }
        val savedMark = readMarksFile().files.getValue("src/demo.ts").marks.single()
        assertEquals(
            hashMarkedLines(splitSourceTextLines("intro\nalpha\nbeta\n"), 2, 2),
            savedMark.textHash,
        )
    }

    fun testDirtyDraftSurvivesContentRevertAndCommitsOnIdenticalContentSave() {
        writeSourceFile("src/revert.ts", "alpha\nbeta\n")
        val file = refreshLocalPath(rootDirectory.resolve("src/revert.ts"))
        val controller = ReviewMarkerController.getInstance(project)
        myFixture.openFileInEditor(file)
        val editor = myFixture.editor
        val document = editor.document
        waitForDocumentState(controller, file, DocumentState.CLEAN)

        val reconcileCountBeforeEdit = controller.reconcileAppliedCountForTest()
        runDocumentEdit { document.insertString(0, "intro\n") }
        waitFor {
            controller.hasDraftForTest(file) &&
                controller.reconcileAppliedCountForTest() > reconcileCountBeforeEdit
        }
        selectLines(editor, 2, 2)
        controller.markSelection(editor, MarkState.REVIEWED)
        waitFor { controller.draftMarksForTest(file)?.singleOrNull()?.startLine == 2 }

        val reconcileCountBeforeRevert = controller.reconcileAppliedCountForTest()
        runDocumentEdit { document.deleteString(0, "intro\n".length) }
        assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(document))
        waitFor {
            controller.reconcileAppliedCountForTest() > reconcileCountBeforeRevert
        }
        assertEquals(DocumentState.DIRTY, controller.documentStateForTest(file))
        assertTrue(controller.hasDraftForTest(file))
        val revertedMark = controller.draftMarksForTest(file)?.singleOrNull()
        assertNotNull(revertedMark)
        assertEquals(1, revertedMark!!.startLine)
        assertTrue(readMarksFile().files.isEmpty())

        runWriteAction { FileDocumentManager.getInstance().saveDocument(document) }
        waitFor {
            !controller.hasDraftForTest(file) &&
                readMarksFile().files["src/revert.ts"]?.marks?.singleOrNull()?.startLine == 1
        }
        val savedMark = readMarksFile().files.getValue("src/revert.ts").marks.single()
        assertEquals(
            hashMarkedLines(splitSourceTextLines("alpha\nbeta\n"), 1, 1),
            savedMark.textHash,
        )
    }

    fun testClosingEditorImmediatelyAfterSaveStillCommitsDraft() {
        writeSourceFile("src/close.ts", "abc\n")
        val file = refreshLocalPath(rootDirectory.resolve("src/close.ts"))
        val controller = ReviewMarkerController.getInstance(project)
        myFixture.openFileInEditor(file)
        val editor = myFixture.editor
        val document = editor.document
        waitForDocumentState(controller, file, DocumentState.CLEAN)

        runDocumentEdit { document.insertString(0, "intro\n") }
        waitFor { controller.hasDraftForTest(file) }
        selectLines(editor, 1, 1)
        controller.markSelection(editor, MarkState.REVIEWED)
        waitFor { controller.draftMarksForTest(file)?.singleOrNull()?.startLine == 1 }

        runWriteAction { FileDocumentManager.getInstance().saveDocument(document) }
        FileEditorManager.getInstance(project).closeFile(file)

        waitFor {
            !controller.hasDraftForTest(file) &&
                readMarksFile().files["src/close.ts"]?.marks?.singleOrNull()?.startLine == 1
        }
        val savedMark = readMarksFile().files.getValue("src/close.ts").marks.single()
        assertEquals(
            hashMarkedLines(splitSourceTextLines("intro\nabc\n"), 1, 1),
            savedMark.textHash,
        )
    }

    fun testTypingRightAfterSaveSkipsCommitAndKeepsDraft() {
        writeSourceFile("src/typing.ts", "abc\n")
        val file = refreshLocalPath(rootDirectory.resolve("src/typing.ts"))
        val controller = ReviewMarkerController.getInstance(project)
        myFixture.openFileInEditor(file)
        val editor = myFixture.editor
        val document = editor.document
        waitForDocumentState(controller, file, DocumentState.CLEAN)

        runDocumentEdit { document.insertString(0, "intro\n") }
        waitFor { controller.hasDraftForTest(file) }
        selectLines(editor, 1, 1)
        controller.markSelection(editor, MarkState.REVIEWED)
        waitFor { controller.draftMarksForTest(file)?.singleOrNull()?.startLine == 1 }

        runWriteAction { FileDocumentManager.getInstance().saveDocument(document) }
        runDocumentEdit { document.insertString(0, "more\n") }
        pumpEventsFor(500)
        assertTrue(controller.hasDraftForTest(file))
        assertEquals(DocumentState.DIRTY, controller.documentStateForTest(file))
        assertEquals(2, controller.draftMarksForTest(file)?.singleOrNull()?.startLine)
        assertTrue(readMarksFile().files.isEmpty())

        runWriteAction { FileDocumentManager.getInstance().saveDocument(document) }
        waitFor {
            !controller.hasDraftForTest(file) &&
                readMarksFile().files["src/typing.ts"]?.marks?.singleOrNull()?.startLine == 2
        }
        val savedMark = readMarksFile().files.getValue("src/typing.ts").marks.single()
        assertEquals(
            hashMarkedLines(splitSourceTextLines("more\nintro\nabc\n"), 2, 2),
            savedMark.textHash,
        )
    }

    fun testExternalMarksFileChangesReloadCleanDisplayAndKeepDirtyDraft() {
        writeSourceFile("src/sync.ts", "alpha\nbeta\n")
        val file = refreshLocalPath(rootDirectory.resolve("src/sync.ts"))
        val controller = ReviewMarkerController.getInstance(project)
        awaitInitialWorkspaceSweep(controller)
        myFixture.openFileInEditor(file)
        val editor = myFixture.editor
        val document = editor.document
        waitForDocumentState(controller, file, DocumentState.CLEAN)

        val sourceLines = splitSourceTextLines("alpha\nbeta\n")
        writeMarksFileThroughVfs(
            mapOf("src/sync.ts" to FileMarks(listOf(createMark("mark-a", 0, 0, sourceLines)))),
        )
        waitFor { controller.persistedMarksForTest(file).map { it.id } == listOf("mark-a") }
        waitFor { renderedMarkCount(editor) == 1 }

        writeMarksFileThroughVfs(
            mapOf(
                "src/sync.ts" to FileMarks(
                    listOf(createMark("mark-b", 1, 1, sourceLines, MarkState.QUESTION)),
                ),
            ),
        )
        waitFor { controller.persistedMarksForTest(file).map { it.id } == listOf("mark-b") }
        waitFor { renderedMarkCount(editor) == 1 }

        runDocumentEdit { document.insertString(0, "intro\n") }
        waitFor {
            controller.hasDraftForTest(file) && controller.documentStateForTest(file) == DocumentState.DIRTY
        }
        val draftBeforeExternalChange = controller.draftMarksForTest(file)
        assertNotNull(draftBeforeExternalChange)

        writeMarksFileThroughVfs(
            mapOf(
                "src/sync.ts" to FileMarks(
                    listOf(createMark("mark-c", 0, 1, sourceLines, MarkState.REVIEWED)),
                ),
            ),
        )
        waitFor { controller.persistedMarksForTest(file).map { it.id } == listOf("mark-c") }
        assertEquals(draftBeforeExternalChange, controller.draftMarksForTest(file))
        assertEquals(DocumentState.DIRTY, controller.documentStateForTest(file))

        val marksFile = refreshLocalPath(marksFilePath())
        runWriteAction { marksFile.delete(project) }
        waitFor { controller.persistedMarksForTest(file).isEmpty() }
        assertEquals(draftBeforeExternalChange, controller.draftMarksForTest(file))
        assertEquals(DocumentState.DIRTY, controller.documentStateForTest(file))
    }

    fun testExternalSourceChangePrunesStaleMarksForUnopenedFile() {
        val originalText = "alpha\nbeta\n"
        writeSourceFile("src/prune.ts", originalText)
        val sourceLines = splitSourceTextLines(originalText)
        writeMarksFile(
            mapOf(
                "src/prune.ts" to FileMarks(
                    listOf(
                        createMark("keep", 0, 0, sourceLines),
                        createMark("remove", 1, 1, sourceLines),
                    ),
                ),
            ),
        )
        val controller = ReviewMarkerController.getInstance(project)
        awaitInitialWorkspaceSweep(controller)
        assertEquals(2, readMarksFile().files["src/prune.ts"]?.marks?.size)

        val sourceFile = refreshLocalPath(rootDirectory.resolve("src/prune.ts"))
        runWriteAction { VfsUtil.saveText(sourceFile, "alpha\nchanged\n") }
        waitFor {
            readMarksFile().files["src/prune.ts"]?.marks?.map { it.id } == listOf("keep")
        }
    }

    fun testStoragePathMarksAreNeverPrunedOrDeletedBySweep() {
        val invalidHash = "sha256:" + "0".repeat(64)
        val storageMark = Mark(
            id = "storage-1",
            startLine = 0,
            endLine = 0,
            state = MarkState.REVIEWED,
            textHash = invalidHash,
            markedAt = "2026-10-24T10:00:00Z",
        )
        val missingMark = storageMark.copy(id = "missing-1")
        val storageFile = rootDirectory.resolve(".human-review-marker/custom.bin")
        Files.createDirectories(storageFile.parent)
        Files.writeString(storageFile, "auxiliary content\n", StandardCharsets.UTF_8)
        writeMarksFile(
            mapOf(
                ".human-review-marker/custom.bin" to FileMarks(listOf(storageMark)),
                "src/missing.ts" to FileMarks(listOf(missingMark)),
            ),
        )
        val controller = ReviewMarkerController.getInstance(project)
        awaitInitialWorkspaceSweep(controller)
        val sweepCountBefore = controller.workspaceSweepCompletedCountForTest()
        controller.refreshWorkspaceStateForTest()
        waitFor {
            controller.workspaceSweepCompletedCountForTest() > sweepCountBefore &&
                readMarksFile().files.keys.toSet() == setOf(".human-review-marker/custom.bin")
        }
    }

    fun testRenamingDirectoryMigratesPersistedMarksByPrefix() {
        writeSourceFile("src/sub/a.ts", "alpha\n")
        writeSourceFile("src2/b.ts", "beta\n")
        writeMarksFile(
            mapOf(
                "src/sub/a.ts" to FileMarks(
                    listOf(createMark("a", 0, 0, splitSourceTextLines("alpha\n"))),
                ),
                "src2/b.ts" to FileMarks(
                    listOf(createMark("b", 0, 0, splitSourceTextLines("beta\n"))),
                ),
            ),
        )
        val controller = ReviewMarkerController.getInstance(project)
        awaitInitialWorkspaceSweep(controller)
        val sourceDirectory = refreshLocalPath(rootDirectory.resolve("src"))
        runWriteAction { sourceDirectory.rename(project, "lib") }
        waitFor {
            val files = readMarksFile().files
            files.keys == setOf("lib/sub/a.ts", "src2/b.ts") &&
                files["lib/sub/a.ts"]?.marks?.singleOrNull()?.id == "a"
        }
    }

    fun testRenamingDirtyFileMigratesDraftToNewPath() {
        writeSourceFile("src/draft.ts", "alpha\nbeta\n")
        val file = refreshLocalPath(rootDirectory.resolve("src/draft.ts"))
        val controller = ReviewMarkerController.getInstance(project)
        awaitInitialWorkspaceSweep(controller)
        myFixture.openFileInEditor(file)
        val editor = myFixture.editor
        val document = editor.document
        waitForDocumentState(controller, file, DocumentState.CLEAN)

        runDocumentEdit { document.insertString(0, "intro\n") }
        waitFor { controller.hasDraftForTest(file) }
        selectLines(editor, 2, 2)
        controller.markSelection(editor, MarkState.REVIEWED)
        waitFor { controller.draftMarksForTest(file)?.singleOrNull()?.startLine == 2 }

        runWriteAction { file.rename(project, "renamed.ts") }
        val renamedFile = refreshLocalPath(rootDirectory.resolve("src/renamed.ts"))
        waitFor {
            controller.hasDraftForTest(renamedFile) &&
                controller.draftMarksForTest(renamedFile)?.singleOrNull()?.startLine == 2 &&
                controller.documentStateForTest(renamedFile) == DocumentState.DIRTY
        }
        assertTrue(readMarksFile().files.isEmpty())

        runWriteAction { FileDocumentManager.getInstance().saveDocument(document) }
        waitFor {
            !controller.hasDraftForTest(renamedFile) &&
                readMarksFile().files["src/renamed.ts"]?.marks?.singleOrNull()?.startLine == 2
        }
        assertNull(readMarksFile().files["src/draft.ts"])
    }

    fun testDeletingSourceFileRemovesMarksEntry() {
        writeSourceFile("src/gone.ts", "alpha\n")
        writeMarksFile(
            mapOf(
                "src/gone.ts" to FileMarks(
                    listOf(createMark("gone", 0, 0, splitSourceTextLines("alpha\n"))),
                ),
            ),
        )
        val controller = ReviewMarkerController.getInstance(project)
        awaitInitialWorkspaceSweep(controller)
        val file = refreshLocalPath(rootDirectory.resolve("src/gone.ts"))
        runWriteAction { file.delete(project) }
        waitFor { readMarksFile().files["src/gone.ts"] == null }
    }

    fun testExternalRefreshRenameCleansOldPathWithoutMigrating() {
        writeSourceFile("src/old.ts", "alpha\n")
        val file = refreshLocalPath(rootDirectory.resolve("src/old.ts"))
        writeMarksFile(
            mapOf(
                "src/old.ts" to FileMarks(
                    listOf(createMark("old", 0, 0, splitSourceTextLines("alpha\n"))),
                ),
            ),
        )
        val controller = ReviewMarkerController.getInstance(project)
        awaitInitialWorkspaceSweep(controller)
        val renameEvent = VFilePropertyChangeEvent(
            VFileEvent.REFRESH_REQUESTOR,
            file,
            "name",
            "old.ts",
            "new.ts",
        )
        RefreshQueue.getInstance().processEvents(true, listOf(renameEvent))
        waitFor { readMarksFile().files.isEmpty() }
    }

    fun testRenamingFileRightAfterSaveStillCommitsDraftToNewPath() {
        writeSourceFile("src/save-rename.ts", "abc\n")
        val file = refreshLocalPath(rootDirectory.resolve("src/save-rename.ts"))
        val controller = ReviewMarkerController.getInstance(project)
        awaitInitialWorkspaceSweep(controller)
        myFixture.openFileInEditor(file)
        val editor = myFixture.editor
        val document = editor.document
        waitForDocumentState(controller, file, DocumentState.CLEAN)

        runDocumentEdit { document.insertString(0, "intro\n") }
        waitFor { controller.hasDraftForTest(file) }
        selectLines(editor, 1, 1)
        controller.markSelection(editor, MarkState.REVIEWED)
        waitFor { controller.draftMarksForTest(file)?.singleOrNull()?.startLine == 1 }

        runWriteAction { FileDocumentManager.getInstance().saveDocument(document) }
        runWriteAction { file.rename(project, "save-renamed.ts") }
        val renamedFile = refreshLocalPath(rootDirectory.resolve("src/save-renamed.ts"))
        waitFor {
            !controller.hasDraftForTest(renamedFile) &&
                readMarksFile().files["src/save-renamed.ts"]?.marks?.singleOrNull()?.startLine == 1 &&
                readMarksFile().files["src/save-rename.ts"] == null
        }
        val savedMark = readMarksFile().files.getValue("src/save-renamed.ts").marks.single()
        assertEquals(
            hashMarkedLines(splitSourceTextLines("intro\nabc\n"), 1, 1),
            savedMark.textHash,
        )
    }

    fun testWorkspaceFallbackReloadsExternallyWrittenMarks() {
        writeSourceFile("src/focus.ts", "alpha\n")
        val file = refreshLocalPath(rootDirectory.resolve("src/focus.ts"))
        val controller = ReviewMarkerController.getInstance(project)
        awaitInitialWorkspaceSweep(controller)
        myFixture.openFileInEditor(file)
        val editor = myFixture.editor
        waitForDocumentState(controller, file, DocumentState.CLEAN)

        writeMarksFile(
            mapOf(
                "src/focus.ts" to FileMarks(
                    listOf(createMark("fallback", 0, 0, splitSourceTextLines("alpha\n"))),
                ),
            ),
        )
        val sweepCountBefore = controller.workspaceSweepCompletedCountForTest()
        controller.refreshWorkspaceStateForTest()
        waitFor {
            controller.workspaceSweepCompletedCountForTest() > sweepCountBefore &&
                controller.persistedMarksForTest(file).map { it.id } == listOf("fallback") &&
                renderedMarkCount(editor) == 1
        }
    }

    fun testCommandsMarkAndClearMarksOnEveryLine() {
        val sourceText = "line0\nline1\nline2\nline3\n"
        writeSourceFile("src/commands.ts", sourceText)
        val file = refreshLocalPath(rootDirectory.resolve("src/commands.ts"))
        val controller = ReviewMarkerController.getInstance(project)
        awaitInitialWorkspaceSweep(controller)
        myFixture.openFileInEditor(file)
        val editor = myFixture.editor
        waitForDocumentState(controller, file, DocumentState.CLEAN)

        selectLines(editor, 1, 2)
        controller.markSelection(editor, MarkState.REVIEWED)
        waitFor {
            readMarksFile().files["src/commands.ts"]?.marks?.singleOrNull()?.let {
                it.startLine == 1 && it.endLine == 2 && it.state == MarkState.REVIEWED
            } == true
        }
        waitFor { renderedGutterLines(editor) == listOf(1, 2) }
        assertTrue(
            editor.markupModel.allHighlighters
                .filter { it.gutterIconRenderer != null }
                .all { it.gutterIconRenderer?.clickAction == null },
        )

        selectLines(editor, 2, 2)
        controller.clearSelection(editor)
        waitFor {
            readMarksFile().files["src/commands.ts"]?.marks?.singleOrNull()?.let {
                it.startLine == 1 && it.endLine == 1
            } == true
        }
        waitFor { renderedGutterLines(editor) == listOf(1) }

        controller.clearFileMarks(editor)
        waitFor { readMarksFile().files["src/commands.ts"] == null }
        waitFor { renderedGutterLines(editor).isEmpty() }
    }

    fun testClearAllMarksInFileInDirtyStateClearsDraftOnly() {
        val originalText = "alpha\nbeta\n"
        val mark = createMark("mark-1", 0, 0, splitSourceTextLines(originalText))
        writeSourceFile("src/dirty-clear.ts", originalText)
        writeMarksFile(mapOf("src/dirty-clear.ts" to FileMarks(listOf(mark))))
        val file = refreshLocalPath(rootDirectory.resolve("src/dirty-clear.ts"))
        val controller = ReviewMarkerController.getInstance(project)
        awaitInitialWorkspaceSweep(controller)
        myFixture.openFileInEditor(file)
        val editor = myFixture.editor
        val document = editor.document
        waitForDocumentState(controller, file, DocumentState.CLEAN)
        waitFor { renderedGutterLines(editor) == listOf(0) }

        runDocumentEdit { document.insertString(0, "intro\n") }
        waitFor {
            controller.hasDraftForTest(file) && controller.documentStateForTest(file) == DocumentState.DIRTY
        }
        controller.clearFileMarks(editor)
        waitFor { controller.draftMarksForTest(file)?.isEmpty() == true }
        assertEquals(1, readMarksFile().files["src/dirty-clear.ts"]?.marks?.size)
        waitFor { renderedGutterLines(editor).isEmpty() }
    }

    fun testSecondSaveDuringFirstWriteTransactionIsCommitted() {
        val adapter = ControllableMarksStorageAdapter()
        try {
            withIsolatedController("save2-write", storageAdapter = adapter) { context ->
                val sourceRelative = "src/save-two.ts"
                val initialText = "alpha\nbeta\n"
                writeIsolatedSource(context.isolatedRoot, sourceRelative, initialText)
                writeIsolatedMarks(
                    context.isolatedRoot,
                    mapOf(
                        sourceRelative to FileMarks(
                            listOf(createMark("m1", 0, 0, splitSourceTextLines(initialText))),
                        ),
                    ),
                )
                val opened = openIsolatedEditor(context, sourceRelative)
                waitFor { context.controller.documentStateForTest(opened.file) == DocumentState.CLEAN }

                runDocumentEdit { opened.document.insertString(0, "first\n") }
                waitFor { context.controller.draftMarksForTest(opened.file)?.singleOrNull()?.startLine == 1 }

                adapter.blockNextTemporaryWrite()
                runWriteAction { FileDocumentManager.getInstance().saveDocument(opened.document) }
                waitFor { adapter.writeBlockEntered.count == 0L }

                runDocumentEdit { opened.document.insertString(0, "second\n") }
                selectLines(opened.editor, 0, 0)
                context.controller.markSelection(opened.editor, MarkState.QUESTION)
                waitFor { context.controller.draftMarksForTest(opened.file)?.size == 2 }

                runWriteAction { FileDocumentManager.getInstance().saveDocument(opened.document) }
                assertFalse(FileDocumentManager.getInstance().isDocumentUnsaved(opened.document))
                assertEquals(
                    "second\nfirst\nalpha\nbeta\n",
                    Files.readString(context.isolatedRoot.resolve(sourceRelative), StandardCharsets.UTF_8),
                )
                assertEquals(1, readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks?.size)

                adapter.releaseWriteBlock.countDown()
                waitFor {
                    !context.controller.hasDraftForTest(opened.file) &&
                        readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks?.size == 2
                }
                val committedMarks = readMarksFileAt(context.isolatedRoot).files.getValue(sourceRelative).marks
                assertEquals(listOf(0, 2), committedMarks.map { it.startLine }.sorted())
                assertEquals("m1", committedMarks.first { it.startLine == 2 }.id)
                assertEquals(DocumentState.CLEAN, context.controller.documentStateForTest(opened.file))
                assertFalse(context.controller.hasDraftForTest(opened.file))

                selectLines(opened.editor, 3, 3)
                context.controller.markSelection(opened.editor, MarkState.QUESTION)
                waitFor {
                    readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks?.size == 3 &&
                        !context.controller.hasDraftForTest(opened.file)
                }
            }
        } finally {
            adapter.releaseAll()
        }
    }

    fun testSecondSaveDuringFirstTransactionReadAbortsStaleMergeAndCommitsLatestDraft() {
        val adapter = ControllableMarksStorageAdapter()
        try {
            withIsolatedController("save2-read", storageAdapter = adapter) { context ->
                val sourceRelative = "src/save-two-read.ts"
                val initialText = "alpha\nbeta\n"
                writeIsolatedSource(context.isolatedRoot, sourceRelative, initialText)
                writeIsolatedMarks(
                    context.isolatedRoot,
                    mapOf(
                        sourceRelative to FileMarks(
                            listOf(createMark("m1", 0, 0, splitSourceTextLines(initialText))),
                        ),
                    ),
                )
                val opened = openIsolatedEditor(context, sourceRelative)
                waitFor { context.controller.documentStateForTest(opened.file) == DocumentState.CLEAN }

                runDocumentEdit { opened.document.insertString(0, "first\n") }
                waitFor { context.controller.draftMarksForTest(opened.file)?.singleOrNull()?.startLine == 1 }

                adapter.blockNextMarksRead()
                runWriteAction { FileDocumentManager.getInstance().saveDocument(opened.document) }
                waitFor { adapter.readBlockEntered.count == 0L }

                runDocumentEdit { opened.document.insertString(0, "second\n") }
                selectLines(opened.editor, 0, 0)
                context.controller.markSelection(opened.editor, MarkState.QUESTION)
                waitFor { context.controller.draftMarksForTest(opened.file)?.size == 2 }
                runWriteAction { FileDocumentManager.getInstance().saveDocument(opened.document) }
                assertFalse(FileDocumentManager.getInstance().isDocumentUnsaved(opened.document))

                adapter.releaseReadBlock.countDown()
                waitFor {
                    !context.controller.hasDraftForTest(opened.file) &&
                        readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks?.size == 2
                }
                val committedMarks = readMarksFileAt(context.isolatedRoot).files.getValue(sourceRelative).marks
                assertEquals(listOf(0, 2), committedMarks.map { it.startLine }.sorted())
                assertEquals(DocumentState.CLEAN, context.controller.documentStateForTest(opened.file))
            }
        } finally {
            adapter.releaseAll()
        }
    }

    fun testReconcileInFlightDoesNotRestoreDraftAfterSaveCommit() {
        val store = GatedWorkspaceMarksStore()
        withIsolatedController("reconcile-save", storeFactory = { store }) { context ->
            val sourceRelative = "src/reconcile-save.ts"
            val initialText = "alpha\nbeta\n"
            writeIsolatedSource(context.isolatedRoot, sourceRelative, initialText)
            writeIsolatedMarks(
                context.isolatedRoot,
                mapOf(
                    sourceRelative to FileMarks(
                        listOf(createMark("m1", 1, 1, splitSourceTextLines(initialText))),
                    ),
                ),
            )
            val opened = openIsolatedEditor(context, sourceRelative)
            waitFor { context.controller.documentStateForTest(opened.file) == DocumentState.CLEAN }

            runDocumentEdit { opened.document.insertString(0, "intro\n") }
            waitFor { context.controller.draftMarksForTest(opened.file)?.size == 1 }
            pumpEventsFor(100)
            waitFor { context.controller.isReconcileIdleForTest() }

            store.blockNextSingleEnsure()
            selectLines(opened.editor, 0, 0)
            context.controller.markSelection(opened.editor, MarkState.QUESTION)
            waitFor { store.singleEnsureEntered.count == 0L }

            try {
                runWriteAction { FileDocumentManager.getInstance().saveDocument(opened.document) }
                waitFor {
                    !context.controller.hasDraftForTest(opened.file) &&
                        context.controller.documentStateForTest(opened.file) == DocumentState.CLEAN &&
                        readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks?.size == 2
                }
            } finally {
                store.releaseSingleEnsure.countDown()
            }

            pumpEventsFor(500)
            waitFor { context.controller.isReconcileIdleForTest() }
            assertFalse(context.controller.hasDraftForTest(opened.file))
            assertNull(context.controller.draftForKeyForTest(opened.key))
            assertEquals(DocumentState.CLEAN, context.controller.stateForKeyForTest(opened.key))
            assertEquals(0, context.controller.sessionDraftCountForTest())
            assertEquals(
                listOf(0, 2),
                readMarksFileAt(context.isolatedRoot).files.getValue(sourceRelative).marks.map { it.startLine }.sorted(),
            )
        }
    }

    fun testReconcileInFlightWhenLastEditorClosesDoesNotRebuildDraft() {
        val store = GatedWorkspaceMarksStore(blockAllInitially = true)
        withIsolatedController("reconcile-close", storeFactory = { store }) { context ->
            val sourceRelative = "src/reconcile-close.ts"
            val initialText = "alpha\nbeta\n"
            writeIsolatedSource(context.isolatedRoot, sourceRelative, initialText)
            writeIsolatedMarks(
                context.isolatedRoot,
                mapOf(
                    sourceRelative to FileMarks(
                        listOf(createMark("m1", 1, 1, splitSourceTextLines(initialText))),
                    ),
                ),
            )
            val opened = openIsolatedEditorWithoutRootWait(context, sourceRelative)
            waitFor { store.enteredEnsureCount.get() >= 2 }

            runDocumentEdit { opened.document.insertString(0, "intro\n") }
            assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(opened.document))
            assertNull(context.controller.draftForKeyForTest(opened.key))

            try {
                runWriteAction { FileEditorManager.getInstance(context.isolatedProject).closeFile(opened.file) }
                waitFor {
                    EditorFactory.getInstance().allEditors.none { editor ->
                        editor.project == context.isolatedProject && editor.document === opened.document
                    }
                }
            } finally {
                store.blockAllEnsures = false
                store.releaseAllEnsures.countDown()
            }

            pumpEventsFor(500)
            waitFor { context.controller.isReconcileIdleForTest() }
            assertNull(context.controller.draftForKeyForTest(opened.key))
            assertNull(context.controller.stateForKeyForTest(opened.key))
            assertEquals(0, context.controller.sessionDraftCountForTest())
        }
    }

    fun testExternallyDeletedDirtyFileClosingClearsDraftWithoutLeakingToRebuiltFile() {
        withIsolatedController("external-delete-close") { context ->
            val sourceRelative = "src/external-gone.ts"
            val initialText = "alpha\nbeta\n"
            writeIsolatedSource(context.isolatedRoot, sourceRelative, initialText)
            writeIsolatedMarks(
                context.isolatedRoot,
                mapOf(
                    sourceRelative to FileMarks(
                        listOf(createMark("m1", 0, 0, splitSourceTextLines(initialText))),
                    ),
                ),
            )
            val opened = openIsolatedEditor(context, sourceRelative)
            waitFor { context.controller.documentStateForTest(opened.file) == DocumentState.CLEAN }

            runDocumentEdit { opened.document.insertString(0, "intro\n") }
            waitFor { context.controller.draftForKeyForTest(opened.key) != null }

            val sourcePath = context.isolatedRoot.resolve(sourceRelative)
            Files.delete(sourcePath)
            runWriteAction { opened.file.refresh(false, false, null) }
            waitFor { !opened.file.isValid }

            runWriteAction { FileEditorManagerEx.getInstanceEx(context.isolatedProject).closeAllFiles() }
            waitFor {
                EditorFactory.getInstance().allEditors.none { editor ->
                    editor.project == context.isolatedProject && editor.document === opened.document
                }
            }
            waitFor {
                context.controller.draftForKeyForTest(opened.key) == null &&
                    context.controller.stateForKeyForTest(opened.key) == null
            }

            context.controller.refreshWorkspaceStateForTest()
            waitFor { readMarksFileAt(context.isolatedRoot).files[sourceRelative] == null }

            writeIsolatedSource(context.isolatedRoot, sourceRelative, "rebuilt content\n")
            val rebuiltFile = refreshLocalPath(sourcePath)
            FileEditorManager.getInstance(context.isolatedProject).openFile(rebuiltFile, true)
            waitFor {
                context.controller.documentStateForTest(rebuiltFile) == DocumentState.CLEAN &&
                    !context.controller.hasDraftForTest(rebuiltFile)
            }
            assertNull(context.controller.draftForKeyForTest(opened.key))
        }
    }

    fun testMovingDirtyFileOutsideContentRootsAbandonsDraftAndRemovesOldMarks() {
        val outsideDirectory = Files.createTempDirectory("hrm-outside-root")
        try {
            withIsolatedController("move-outside-root") { context ->
                val sourceRelative = "src/move-out.ts"
                val initialText = "alpha\nbeta\n"
                writeIsolatedSource(context.isolatedRoot, sourceRelative, initialText)
                writeIsolatedMarks(
                    context.isolatedRoot,
                    mapOf(
                        sourceRelative to FileMarks(
                            listOf(createMark("m1", 0, 0, splitSourceTextLines(initialText))),
                        ),
                    ),
                )
                val opened = openIsolatedEditor(context, sourceRelative)
                waitFor { context.controller.documentStateForTest(opened.file) == DocumentState.CLEAN }

                runDocumentEdit { opened.document.insertString(0, "intro\n") }
                waitFor { context.controller.draftForKeyForTest(opened.key) != null }

                val oldAbsolutePath = context.isolatedRoot.resolve(sourceRelative).toAbsolutePath().normalize()
                val newAbsolutePath = outsideDirectory.resolve("move-out.ts").toAbsolutePath().normalize()
                val resolver = IntelliJWorkspaceResolver(context.isolatedProject)
                assertNull(resolver.resolvePath(newAbsolutePath.toString()))
                Files.move(oldAbsolutePath, newAbsolutePath)
                refreshLocalPath(outsideDirectory)
                context.controller.handlePathRenameForTest(
                    oldAbsolutePath.toString(),
                    newAbsolutePath.toString(),
                    fromRefresh = false,
                )

                waitFor {
                    context.controller.draftForKeyForTest(opened.key) == null &&
                        readMarksFileAt(context.isolatedRoot).files[sourceRelative] == null
                }

                runWriteAction { FileDocumentManager.getInstance().saveDocument(opened.document) }
                runWriteAction { FileEditorManagerEx.getInstanceEx(context.isolatedProject).closeAllFiles() }
                context.controller.refreshWorkspaceStateForTest()
                pumpEventsFor(300)
                assertTrue(readMarksFileAt(context.isolatedRoot).files.isEmpty())
                assertNull(context.controller.draftForKeyForTest(opened.key))
            }
        } finally {
            deleteRecursively(outsideDirectory)
        }
    }

    fun testAsyncDraftCommandUsesOriginalSelectionRatherThanNewSelection() {
        val store = GatedWorkspaceMarksStore(blockAllInitially = true)
        withIsolatedController("async-command-range", storeFactory = { store }) { context ->
            val sourceRelative = "src/async-command.ts"
            val initialText = "line0\nline1\nline2\nline3\nline4\nline5\nline6\n"
            writeIsolatedSource(context.isolatedRoot, sourceRelative, initialText)
            val opened = openIsolatedEditorWithoutRootWait(context, sourceRelative)
            waitFor { store.enteredEnsureCount.get() >= 2 }

            try {
                runDocumentEdit { opened.document.insertString(0, "changed\n") }
                assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(opened.document))
                assertNull(context.controller.draftForKeyForTest(opened.key))

                selectLines(opened.editor, 3, 3)
                context.controller.markSelection(opened.editor, MarkState.REVIEWED)
                waitFor { store.enteredEnsureCount.get() >= 3 }

                selectLines(opened.editor, 6, 6)
            } finally {
                store.blockAllEnsures = false
                store.releaseAllEnsures.countDown()
            }

            waitFor {
                context.controller.draftMarksForTest(opened.file)?.singleOrNull()?.startLine == 3
            }
            val draftMarks = context.controller.draftMarksForTest(opened.file).orEmpty()
            assertEquals(1, draftMarks.size)
            assertEquals(3, draftMarks.single().startLine)
            assertEquals(3, draftMarks.single().endLine)
            assertTrue(readMarksFileAt(context.isolatedRoot).files[sourceRelative] == null)
        }
    }

    fun testCaseOnlyFileRenameMigratesDraftStateAndWritesOnlyNewKey() {
        withIsolatedController("case-only-rename") { context ->
            val oldRelative = "src/case-file.ts"
            val newRelative = "src/CASE-FILE.ts"
            val initialText = "alpha\nbeta\n"
            writeIsolatedSource(context.isolatedRoot, oldRelative, initialText)
            val file = refreshLocalPath(context.isolatedRoot.resolve(oldRelative))
            val fileEditors = FileEditorManager.getInstance(context.isolatedProject).openFile(file, true)
            val editor = fileEditors.filterIsInstance<TextEditor>().first().editor
            val document = editor.document
            val oldKey = context.isolatedRoot.resolve(oldRelative).toAbsolutePath().normalize().toString()
            val newKey = context.isolatedRoot.resolve(newRelative).toAbsolutePath().normalize().toString()
            waitFor { context.controller.documentStateForTest(file) == DocumentState.CLEAN }

            runDocumentEdit { document.insertString(0, "intro\n") }
            waitFor { context.controller.draftForKeyForTest(oldKey) != null }
            selectLines(editor, 1, 1)
            context.controller.markSelection(editor, MarkState.QUESTION)
            waitFor { context.controller.draftMarksForTest(file)?.singleOrNull()?.startLine == 1 }

            runWriteAction { file.rename(context.isolatedProject, "CASE-FILE.ts") }
            val renamedFile = refreshLocalPath(context.isolatedRoot.resolve(newRelative))

            waitFor {
                context.controller.draftForKeyForTest(newKey)?.localIds?.isNotEmpty() == true &&
                    context.controller.stateForKeyForTest(newKey) == DocumentState.DIRTY &&
                    context.controller.draftForKeyForTest(oldKey) == null
            }
            assertEquals(1, context.controller.draftForKeyForTest(newKey)?.marks?.size)

            runWriteAction { FileDocumentManager.getInstance().saveDocument(document) }
            waitFor {
                context.controller.draftForKeyForTest(newKey) == null &&
                    readMarksFileAt(context.isolatedRoot).files[newRelative]?.marks?.singleOrNull()?.startLine == 1
            }
            assertNull(readMarksFileAt(context.isolatedRoot).files[oldRelative])
            assertNull(context.controller.stateForKeyForTest(oldKey))
            assertTrue(renamedFile.isValid)
        }
    }

    fun testVfsCreateEventAfterAtomicReplacementPrunesStaleMarksWithoutFocusChange() {
        withIsolatedController("create-event-prune") { context ->
            val sourceRelative = "src/atomic-create.ts"
            val originalText = "alpha\nbeta\n"
            writeIsolatedSource(context.isolatedRoot, sourceRelative, originalText)
            writeIsolatedMarks(
                context.isolatedRoot,
                mapOf(
                    sourceRelative to FileMarks(
                        listOf(
                            createMark("keep", 0, 0, splitSourceTextLines(originalText)),
                            createMark("remove", 1, 1, splitSourceTextLines(originalText)),
                        ),
                    ),
                ),
            )
            awaitInitialWorkspaceSweep(context.controller)
            context.store.ensureRootLoaded(context.isolatedRoot)

            writeIsolatedSource(context.isolatedRoot, sourceRelative, "alpha\nchanged\n")
            val sourceFile = refreshLocalPath(context.isolatedRoot.resolve(sourceRelative))
            runWriteAction { sourceFile.refresh(false, false, null) }
            val parentVirtualFile = requireNotNull(sourceFile.parent)
            val createEvent = VFileCreateEvent(
                VFileEvent.REFRESH_REQUESTOR,
                parentVirtualFile,
                sourceFile.name,
                false,
                FileAttributes(false, true, false, false, 0L, 0L, false),
                null,
                emptyArray(),
            )
            context.controller.dispatchVfsEventForTest(createEvent)

            waitFor {
                readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks?.map { it.id } ==
                    listOf("keep")
            }
        }
    }

    fun testReappearingSourceDuringDeleteDelayPrunesInsteadOfSkipping() {
        withIsolatedController("delete-delay-recreate") { context ->
            val sourceRelative = "src/delete-recreate.ts"
            val originalText = "alpha\nbeta\n"
            writeIsolatedSource(context.isolatedRoot, sourceRelative, originalText)
            writeIsolatedMarks(
                context.isolatedRoot,
                mapOf(
                    sourceRelative to FileMarks(
                        listOf(
                            createMark("keep", 0, 0, splitSourceTextLines(originalText)),
                            createMark("remove", 1, 1, splitSourceTextLines(originalText)),
                        ),
                    ),
                ),
            )
            awaitInitialWorkspaceSweep(context.controller)
            context.store.ensureRootLoaded(context.isolatedRoot)
            val sourceFile = refreshLocalPath(context.isolatedRoot.resolve(sourceRelative))

            writeIsolatedSource(context.isolatedRoot, sourceRelative, "alpha\nchanged\n")
            runWriteAction { sourceFile.refresh(false, false, null) }
            context.controller.dispatchVfsEventForTest(
                VFileDeleteEvent(VFileEvent.REFRESH_REQUESTOR, sourceFile),
            )

            waitFor(timeoutSeconds = 10) {
                readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks?.map { it.id } ==
                    listOf("keep")
            }
        }
    }

    fun testExternalRefreshRenameReplacementPrunesTargetSourceWithoutFocusChange() {
        withIsolatedController("refresh-move-prune") { context ->
            val sourceRelative = "src/atomic-rename.ts"
            val originalText = "alpha\nbeta\n"
            writeIsolatedSource(context.isolatedRoot, sourceRelative, originalText)
            writeIsolatedMarks(
                context.isolatedRoot,
                mapOf(
                    sourceRelative to FileMarks(
                        listOf(
                            createMark("keep", 0, 0, splitSourceTextLines(originalText)),
                            createMark("remove", 1, 1, splitSourceTextLines(originalText)),
                        ),
                    ),
                ),
            )
            awaitInitialWorkspaceSweep(context.controller)
            context.store.ensureRootLoaded(context.isolatedRoot)

            writeIsolatedSource(context.isolatedRoot, sourceRelative, "alpha\nchanged\n")
            val targetFile = refreshLocalPath(context.isolatedRoot.resolve(sourceRelative))
            runWriteAction { targetFile.refresh(false, false, null) }
            val renameEvent = VFilePropertyChangeEvent(
                VFileEvent.REFRESH_REQUESTOR,
                targetFile,
                "name",
                "atomic-rename.ts.tmp",
                "atomic-rename.ts",
            )
            context.controller.dispatchVfsEventForTest(renameEvent)

            waitFor {
                val files = readMarksFileAt(context.isolatedRoot).files
                files[sourceRelative]?.marks?.map { it.id } == listOf("keep") &&
                    files.keys.none { it.endsWith(".tmp") }
            }
        }
    }

    private class OpenedIsolatedDocument(
        val file: VirtualFile,
        val editor: Editor,
        val document: Document,
        val key: String,
    )

    private data class IsolatedControllerContext(
        val isolatedProject: Project,
        val isolatedRoot: Path,
        val store: WorkspaceMarksStore,
        val controller: ReviewMarkerController,
    )

    private fun withIsolatedController(
        scenarioName: String,
        storageAdapter: MarksStorageAdapter = IntelliJMarkStorageAdapter(),
        storeFactory: (MarksStorageAdapter) -> WorkspaceMarksStore = { adapter ->
            WorkspaceMarksStore(adapter, logMessage = {})
        },
        body: (IsolatedControllerContext) -> Unit,
    ) {
        val isolatedRoot = Files.createTempDirectory("hrm-isolated-$scenarioName")
        val builder = IdeaTestFixtureFactory.getFixtureFactory()
            .createFixtureBuilder("hrm-$scenarioName", false)
        builder.addModule(EmptyModuleFixtureBuilder::class.java)
        val fixture = builder.fixture
        fixture.setUp()
        val store = storeFactory(storageAdapter)
        var controller: ReviewMarkerController? = null
        var isolatedProject: Project? = null
        try {
            val project = fixture.project
            isolatedProject = project
            val rootVirtualFile = refreshLocalPath(isolatedRoot)
            ModuleRootModificationUtil.addContentRoot(fixture.module, rootVirtualFile)
            val createdController = ReviewMarkerController(project, store)
            controller = createdController
            body(IsolatedControllerContext(project, isolatedRoot, store, createdController))
        } finally {
            try {
                isolatedProject?.let { project ->
                    runWriteAction { FileEditorManagerEx.getInstanceEx(project).closeAllFiles() }
                }
                controller?.let { instance -> Disposer.dispose(instance) }
            } finally {
                try {
                    fixture.tearDown()
                } finally {
                    deleteRecursively(isolatedRoot)
                }
            }
        }
    }

    private fun openIsolatedEditor(
        context: IsolatedControllerContext,
        relativePath: String,
    ): OpenedIsolatedDocument {
        val opened = openIsolatedEditorWithoutRootWait(context, relativePath)
        waitFor { context.controller.isRootLoadedForTest(opened.file) }
        return opened
    }

    private fun openIsolatedEditorWithoutRootWait(
        context: IsolatedControllerContext,
        relativePath: String,
    ): OpenedIsolatedDocument {
        val file = refreshLocalPath(context.isolatedRoot.resolve(relativePath))
        val fileEditors = FileEditorManager.getInstance(context.isolatedProject).openFile(file, true)
        val editor = fileEditors.filterIsInstance<TextEditor>().first().editor
        val document = editor.document
        val key = context.isolatedRoot.resolve(relativePath).toAbsolutePath().normalize().toString()
        return OpenedIsolatedDocument(file, editor, document, key)
    }

    private fun writeIsolatedSource(root: Path, relativePath: String, content: String) {
        val path = root.resolve(relativePath)
        Files.createDirectories(path.parent)
        Files.writeString(path, content, StandardCharsets.UTF_8)
    }

    private fun writeIsolatedMarks(root: Path, files: Map<String, FileMarks>) {
        val directory = Files.createDirectories(root.resolve(".human-review-marker"))
        Files.writeString(
            directory.resolve("marks.json"),
            serializeMarksFile(MarksFile(files = files)),
            StandardCharsets.UTF_8,
        )
    }

    private fun readMarksFileAt(root: Path): MarksFile {
        val path = root.resolve(".human-review-marker").resolve("marks.json")
        if (!Files.exists(path)) {
            return MarksFile(files = emptyMap())
        }
        return parseMarksFile(Files.readString(path, StandardCharsets.UTF_8))
    }

    private fun waitForDocumentState(
        controller: ReviewMarkerController,
        file: VirtualFile,
        expectedState: DocumentState,
    ) {
        waitFor {
            controller.isRootLoadedForTest(file) &&
                controller.documentStateForTest(file) == expectedState
        }
    }

    private fun awaitInitialWorkspaceSweep(controller: ReviewMarkerController) {
        waitFor { controller.workspaceSweepCompletedCountForTest() >= 1L }
    }

    private fun renderedMarkCount(editor: Editor): Int {
        return editor.markupModel.allHighlighters.count { highlighter ->
            highlighter.layer == HighlighterLayer.ADDITIONAL_SYNTAX && highlighter.gutterIconRenderer != null
        }
    }

    private fun renderedGutterLines(editor: Editor): List<Int> {
        val document = editor.document
        return editor.markupModel.allHighlighters
            .filter { highlighter ->
                highlighter.layer == HighlighterLayer.ADDITIONAL_SYNTAX && highlighter.gutterIconRenderer != null
            }
            .map { highlighter -> document.getLineNumber(highlighter.startOffset) }
            .sorted()
    }

    private fun marksFilePath(): Path {
        return rootDirectory.resolve(".human-review-marker").resolve("marks.json")
    }

    private fun waitFor(timeoutSeconds: Int = 15, condition: () -> Boolean) {
        PlatformTestUtil.waitWithEventsDispatching(
            "Condition was not satisfied within timeout",
            { condition() },
            timeoutSeconds,
        )
    }

    private fun pumpEventsFor(durationMilliseconds: Long) {
        val deadline = System.currentTimeMillis() + durationMilliseconds
        while (System.currentTimeMillis() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(20)
        }
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
    }

    private fun runWriteAction(action: () -> Unit) {
        ApplicationManager.getApplication().runWriteAction(action)
    }

    private fun runDocumentEdit(action: () -> Unit) {
        CommandProcessor.getInstance().executeCommand(
            project,
            { ApplicationManager.getApplication().runWriteAction(action) },
            "test edit",
            null,
        )
    }

    private fun selectLines(editor: com.intellij.openapi.editor.Editor, startLine: Int, endLine: Int) {
        val document = editor.document
        editor.selectionModel.setSelection(
            document.getLineStartOffset(startLine),
            document.getLineEndOffset(endLine),
        )
    }

    private fun writeSourceFile(relativePath: String, content: String) {
        val path = rootDirectory.resolve(relativePath)
        Files.createDirectories(path.parent)
        Files.writeString(path, content, StandardCharsets.UTF_8)
    }

    private fun writeMarksFileThroughVfs(files: Map<String, FileMarks>) {
        val content = serializeMarksFile(MarksFile(files = files))
        runWriteAction {
            val rootVirtualFile = refreshLocalPath(rootDirectory)
            val marksDirectory = rootVirtualFile.findChild(".human-review-marker")
                ?: rootVirtualFile.createChildDirectory(project, ".human-review-marker")
            val marksFile = marksDirectory.findChild("marks.json")
                ?: marksDirectory.createChildData(project, "marks.json")
            VfsUtil.saveText(marksFile, content)
        }
    }

    private fun writeMarksFile(files: Map<String, FileMarks>) {
        val marksDirectory = Files.createDirectories(rootDirectory.resolve(".human-review-marker"))
        Files.writeString(
            marksDirectory.resolve("marks.json"),
            serializeMarksFile(MarksFile(files = files)),
            StandardCharsets.UTF_8,
        )
    }

    private fun readMarksFile(): MarksFile {
        val path = rootDirectory.resolve(".human-review-marker").resolve("marks.json")
        if (!Files.exists(path)) {
            return MarksFile(files = emptyMap())
        }
        return parseMarksFile(Files.readString(path, StandardCharsets.UTF_8))
    }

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
            markedAt = "2026-10-24T10:00:00Z",
        )
    }

    private fun refreshLocalPath(path: Path): VirtualFile {
        return requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)) {
            "Cannot find VFS file for $path"
        }
    }

    private fun deleteRecursively(directory: Path) {
        if (!Files.exists(directory)) {
            return
        }
        Files.walk(directory).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    private class ControllableMarksStorageAdapter : MarksStorageAdapter {
        private val delegate = IntelliJMarkStorageAdapter()
        private val armWriteBlock = AtomicBoolean(false)
        private val armReadBlock = AtomicBoolean(false)
        val writeBlockEntered = CountDownLatch(1)
        val releaseWriteBlock = CountDownLatch(1)
        val readBlockEntered = CountDownLatch(1)
        val releaseReadBlock = CountDownLatch(1)

        fun blockNextTemporaryWrite() {
            armWriteBlock.set(true)
        }

        fun blockNextMarksRead() {
            armReadBlock.set(true)
        }

        fun releaseAll() {
            releaseWriteBlock.countDown()
            releaseReadBlock.countDown()
        }

        override fun readText(filePath: Path): String? {
            if (armReadBlock.compareAndSet(true, false)) {
                readBlockEntered.countDown()
                releaseReadBlock.await(30, TimeUnit.SECONDS)
            }
            return delegate.readText(filePath)
        }

        override fun ensureDirectory(directoryPath: Path) {
            delegate.ensureDirectory(directoryPath)
        }

        override fun writeText(filePath: Path, content: String) {
            if (filePath.fileName.toString().endsWith(".tmp") && armWriteBlock.compareAndSet(true, false)) {
                writeBlockEntered.countDown()
                releaseWriteBlock.await(30, TimeUnit.SECONDS)
            }
            delegate.writeText(filePath, content)
        }

        override fun rename(sourcePath: Path, targetPath: Path) {
            delegate.rename(sourcePath, targetPath)
        }

        override fun deleteFileIfExists(filePath: Path) {
            delegate.deleteFileIfExists(filePath)
        }

        override fun onFileReplaced(filePath: Path) {
            delegate.onFileReplaced(filePath)
        }
    }

    private class GatedWorkspaceMarksStore(
        blockAllInitially: Boolean = false,
    ) : WorkspaceMarksStore(IntelliJMarkStorageAdapter(), logMessage = {}) {
        private val armSingleEnsureBlock = AtomicBoolean(false)
        @Volatile
        var blockAllEnsures: Boolean = blockAllInitially
        val singleEnsureEntered = CountDownLatch(1)
        val releaseSingleEnsure = CountDownLatch(1)
        val releaseAllEnsures = CountDownLatch(1)
        val enteredEnsureCount = AtomicInteger(0)

        fun blockNextSingleEnsure() {
            armSingleEnsureBlock.set(true)
        }

        override fun ensureRootLoaded(rootDirectory: Path) {
            enteredEnsureCount.incrementAndGet()
            if (armSingleEnsureBlock.compareAndSet(true, false)) {
                singleEnsureEntered.countDown()
                releaseSingleEnsure.await(30, TimeUnit.SECONDS)
            }
            if (blockAllEnsures) {
                releaseAllEnsures.await(30, TimeUnit.SECONDS)
            }
            super.ensureRootLoaded(rootDirectory)
        }
    }
}
