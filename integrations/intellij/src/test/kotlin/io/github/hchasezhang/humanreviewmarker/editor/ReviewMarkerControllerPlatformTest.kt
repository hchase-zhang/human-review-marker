package io.github.hchasezhang.humanreviewmarker.editor

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.SavingRequestor
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.RefreshQueue
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.hchasezhang.humanreviewmarker.core.DocumentState
import io.github.hchasezhang.humanreviewmarker.core.FileMarks
import io.github.hchasezhang.humanreviewmarker.core.Mark
import io.github.hchasezhang.humanreviewmarker.core.MarkState
import io.github.hchasezhang.humanreviewmarker.core.MarksFile
import io.github.hchasezhang.humanreviewmarker.core.hashMarkedLines
import io.github.hchasezhang.humanreviewmarker.core.parseMarksFile
import io.github.hchasezhang.humanreviewmarker.core.serializeMarksFile
import io.github.hchasezhang.humanreviewmarker.core.splitSourceTextLines
import io.github.hchasezhang.humanreviewmarker.core.validateMarksAgainstLines
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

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

    fun testBurstEditsInOneWriteActionCoalesceRenderPassesAndMatchDraftHashes() {
        val sourceText = "alpha\nbeta\ngamma\n"
        writeSourceFile("src/burst-render.ts", sourceText)
        writeMarksFile(
            mapOf(
                "src/burst-render.ts" to FileMarks(
                    listOf(
                        createMark("m-alpha", 0, 0, splitSourceTextLines(sourceText)),
                        createMark("m-gamma", 2, 2, splitSourceTextLines(sourceText)),
                    ),
                ),
            ),
        )
        val file = refreshLocalPath(rootDirectory.resolve("src/burst-render.ts"))
        val controller = ReviewMarkerController.getInstance(project)
        myFixture.openFileInEditor(file)
        val editor = myFixture.editor
        val document = editor.document
        waitForDocumentState(controller, file, DocumentState.CLEAN)
        waitFor { renderedGutterLines(editor) == listOf(0, 2) }

        val renderPassesBefore = controller.renderExecutionCountForTest()
        runDocumentEdit {
            repeat(20) {
                document.insertString(0, "row\n")
            }
        }

        waitFor { renderedGutterLines(editor) == listOf(20, 22) }
        val passesDuringBurst = controller.renderExecutionCountForTest() - renderPassesBefore
        assertTrue("Expected coalesced render passes, got $passesDuringBurst", passesDuringBurst <= 4)

        val draftMarks = controller.draftMarksForTest(file).orEmpty()
        assertEquals(2, draftMarks.size)
        assertEquals(listOf(20, 22), draftMarks.map { it.startLine })
        val currentLines = splitSourceTextLines(document.text)
        assertEquals(draftMarks, validateMarksAgainstLines(draftMarks, currentLines))
        assertEquals(
            draftMarks.map { hashMarkedLines(currentLines, it.startLine, it.endLine) },
            draftMarks.map { it.textHash },
        )
    }

    fun testCoalescedRenderFiltersPersistedMarksByCurrentBufferHash() {
        val sourceText = "actual alpha\nbeta\n"
        writeSourceFile("src/hash-guard.ts", sourceText)
        val mismatchedHash = hashMarkedLines(listOf("stale alpha"), 0, 0)
        val staleMark = createMark("stale", 0, 0, listOf("stale alpha")).copy(textHash = mismatchedHash)
        writeMarksFile(
            mapOf(
                "src/hash-guard.ts" to FileMarks(
                    listOf(staleMark, createMark("valid", 1, 1, splitSourceTextLines(sourceText))),
                ),
            ),
        )
        val file = refreshLocalPath(rootDirectory.resolve("src/hash-guard.ts"))
        val controller = ReviewMarkerController.getInstance(project)
        myFixture.openFileInEditor(file)
        val editor = myFixture.editor

        waitFor {
            controller.isRootLoadedForTest(file) &&
                controller.persistedMarksForTest(file).size == 2 &&
                renderedGutterLines(editor) == listOf(1)
        }
        pumpEventsFor(150)
        assertEquals(listOf(1), renderedGutterLines(editor))
    }

    fun testBulkVfsFilterDropsUnrelatedPathsAndCoalescesContentChanges() {
        writeSourceFile("src/vfs-bulk.ts", "alpha\n")
        val insideFile = refreshLocalPath(rootDirectory.resolve("src/vfs-bulk.ts"))
        writeMarksFile(emptyMap())
        val storageFile = refreshLocalPath(rootDirectory.resolve(".human-review-marker/marks.json"))
        val outsidePath = Files.createTempFile("hrm-vfs-outside-", ".ts")
        try {
            val outsideFile = refreshLocalPath(outsidePath)
            assertNull(IntelliJWorkspaceResolver(project).resolvePath(outsideFile.path))

            val nonSaveFirst = VFileContentChangeEvent(Any(), insideFile, 1L, 1L)
            val saveRequestor = object : SavingRequestor {}
            val saveEvent = VFileContentChangeEvent(saveRequestor, insideFile, 2L, 2L)
            val nonSaveLast = VFileContentChangeEvent(Any(), insideFile, 3L, 3L)
            val outsideEvent = VFileContentChangeEvent(Any(), outsideFile, 1L, 1L)
            val nonRenameProperty = VFilePropertyChangeEvent(Any(), insideFile, "writable", false, true)
            val storageDeleteEvent = VFileDeleteEvent(Any(), storageFile)

            val filtered = ReviewMarkerController.getInstance(project).filterAndCoalesceBulkVfsEvents(
                listOf(nonSaveFirst, outsideEvent, saveEvent, nonRenameProperty, nonSaveLast, storageDeleteEvent),
            )

            assertEquals(3, filtered.size)
            assertSame(saveEvent, filtered[0])
            assertSame(nonSaveLast, filtered[1])
            assertSame(storageDeleteEvent, filtered[2])
        } finally {
            Files.deleteIfExists(outsidePath)
        }
    }

    fun testActionsAreDumbAwareAndFilterNonLocalOrStorageTargets() {
        val markReviewed = MarkAsReviewedAction()
        val markQuestion = MarkAsQuestionAction()
        val clearSelection = ClearMarksInSelectionAction()
        val clearAll = ClearAllMarksInFileAction()
        val allActions = listOf(markReviewed, markQuestion, clearSelection, clearAll)
        assertTrue(allActions.all { it is DumbAware })

        writeSourceFile("src/action-target.ts", "alpha\nbeta\n")
        val localFile = refreshLocalPath(rootDirectory.resolve("src/action-target.ts"))
        myFixture.openFileInEditor(localFile)
        val editor = myFixture.editor
        selectLines(editor, 0, 0)

        assertTrue(actionPresentationEnabled(markReviewed, editor, localFile))
        assertTrue(actionPresentationEnabled(clearAll, editor, localFile))

        editor.selectionModel.removeSelection()
        assertFalse(actionPresentationEnabled(markReviewed, editor, localFile))
        assertFalse(actionPresentationEnabled(markQuestion, editor, localFile))
        assertFalse(actionPresentationEnabled(clearSelection, editor, localFile))
        assertTrue(actionPresentationEnabled(clearAll, editor, localFile))
        selectLines(editor, 0, 0)

        val nonLocalVirtualFile = LightVirtualFile("scratch.ts", "scratch content")
        assertTrue(allActions.none { action -> actionPresentationEnabled(action, editor, nonLocalVirtualFile) })
        assertFalse(isMarkableSourceFile(null, project))

        writeMarksFile(emptyMap())
        val storageFile = refreshLocalPath(rootDirectory.resolve(".human-review-marker/marks.json"))
        assertTrue(allActions.none { action -> actionPresentationEnabled(action, editor, storageFile) })
        val rootDirectoryFile = refreshLocalPath(rootDirectory)
        assertTrue(allActions.none { action -> actionPresentationEnabled(action, editor, rootDirectoryFile) })
        assertTrue(allActions.none { action -> actionPresentationEnabled(action, null, localFile) })

        // Only the root-level .human-review-marker directory is storage; nested directories
        // with the same name contain ordinary source files.
        writeSourceFile("src/.human-review-marker/notes.ts", "val x = 1\n")
        val nestedStorageNamedSource = refreshLocalPath(rootDirectory.resolve("src/.human-review-marker/notes.ts"))
        assertTrue(isMarkableSourceFile(nestedStorageNamedSource, project))
        assertTrue(actionPresentationEnabled(clearAll, editor, nestedStorageNamedSource))

        val nestedSubDir = rootDirectory.resolve(".human-review-marker/sub")
        Files.createDirectories(nestedSubDir)
        Files.writeString(nestedSubDir.resolve("extra.json"), "{}")
        val storageSubFile = refreshLocalPath(nestedSubDir.resolve("extra.json"))
        assertFalse(isMarkableSourceFile(storageSubFile, project))
        assertFalse(actionPresentationEnabled(clearAll, editor, storageSubFile))

        val outsideDirectory = Files.createTempDirectory("hrm-outside-action")
        try {
            val outsidePath = outsideDirectory.resolve("outside.ts")
            Files.writeString(outsidePath, "outside\n")
            val outsideFile = refreshLocalPath(outsidePath)
            assertFalse(isMarkableSourceFile(outsideFile, project))
            assertTrue(allActions.none { action -> actionPresentationEnabled(action, editor, outsideFile) })
        } finally {
            runCatching { Files.deleteIfExists(outsideDirectory.resolve("outside.ts")) }
            runCatching { Files.deleteIfExists(outsideDirectory) }
        }
    }

    private fun actionPresentationEnabled(
        action: com.intellij.openapi.actionSystem.AnAction,
        editor: Editor?,
        file: VirtualFile?,
    ): Boolean {
        val dataContext = DataContext { dataId ->
            when (dataId) {
                CommonDataKeys.EDITOR.name -> editor
                CommonDataKeys.VIRTUAL_FILE.name -> file
                CommonDataKeys.PROJECT.name -> project
                else -> null
            }
        }
        val event = AnActionEvent.createFromDataContext(
            "EditorPopupMenu",
            Presentation(),
            dataContext,
        )
        action.update(event)
        return event.presentation.isEnabledAndVisible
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
}
