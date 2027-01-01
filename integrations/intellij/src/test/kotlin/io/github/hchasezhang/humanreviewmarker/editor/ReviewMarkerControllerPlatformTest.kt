package io.github.hchasezhang.humanreviewmarker.editor

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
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

    private fun waitFor(timeoutMilliseconds: Int = 15_000, condition: () -> Boolean) {
        PlatformTestUtil.waitWithEventsDispatching(
            "Condition was not satisfied within timeout",
            { condition() },
            timeoutMilliseconds,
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
    ): Mark {
        return Mark(
            id = id,
            startLine = startLine,
            endLine = endLine,
            state = MarkState.REVIEWED,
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
