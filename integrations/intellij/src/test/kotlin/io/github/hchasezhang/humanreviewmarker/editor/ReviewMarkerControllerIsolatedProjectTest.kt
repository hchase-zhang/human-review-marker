package io.github.hchasezhang.humanreviewmarker.editor

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileAttributes
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import io.github.hchasezhang.humanreviewmarker.core.DocumentState
import io.github.hchasezhang.humanreviewmarker.core.FileMarks
import io.github.hchasezhang.humanreviewmarker.core.Mark
import io.github.hchasezhang.humanreviewmarker.core.MarkState
import io.github.hchasezhang.humanreviewmarker.core.MarksFile
import io.github.hchasezhang.humanreviewmarker.core.hashMarkedLines
import io.github.hchasezhang.humanreviewmarker.core.parseMarksFile
import io.github.hchasezhang.humanreviewmarker.core.serializeMarksFile
import io.github.hchasezhang.humanreviewmarker.core.splitSourceTextLines
import io.github.hchasezhang.humanreviewmarker.storage.ManualMarksRetryScheduler
import io.github.hchasezhang.humanreviewmarker.storage.MarksStorageAdapter
import io.github.hchasezhang.humanreviewmarker.storage.WorkspaceMarksStore
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ReviewMarkerControllerIsolatedProjectTest : HeavyPlatformTestCase() {
    public override fun setUp() {
        super.setUp()
        rootDirectory = Files.createTempDirectory("hrm-isolated-root")
        val rootVirtualFile = refreshLocalPath(rootDirectory)
        ModuleRootModificationUtil.addContentRoot(module, rootVirtualFile)
    }

    public override fun tearDown() {
        try {
            if (::rootDirectory.isInitialized) {
                runWriteAction { FileEditorManagerEx.getInstanceEx(project).closeAllFiles() }
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            }
            for (disposable in serviceDisposables.asReversed()) {
                Disposer.dispose(disposable)
            }
            serviceDisposables.clear()
            for (controller in createdControllers) {
                Disposer.dispose(controller)
            }
            createdControllers.clear()
            super.tearDown()
        } finally {
            if (::rootDirectory.isInitialized) {
                deleteRecursively(rootDirectory)
            }
        }
    }

    private lateinit var rootDirectory: Path
    private val createdControllers = mutableListOf<ReviewMarkerController>()
    private val serviceDisposables = mutableListOf<com.intellij.openapi.Disposable>()

    private fun awaitInitialWorkspaceSweep(controller: ReviewMarkerController) {
        waitFor { controller.workspaceSweepCompletedCountForTest() >= 1L }
    }

    private fun selectLines(editor: Editor, startLine: Int, endLine: Int) {
        val document = editor.document
        editor.selectionModel.setSelection(
            document.getLineStartOffset(startLine),
            document.getLineEndOffset(endLine),
        )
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

    fun testSecondSaveDuringFirstWriteTransactionIsCommitted() {
        val adapter = ControllableMarksStorageAdapter()
        withIsolatedController("save2-write", storageAdapter = adapter) { context ->
            try {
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
            } finally {
                adapter.releaseAll()
            }
        }
    }

    fun testSecondSaveDuringFirstTransactionReadAbortsStaleMergeAndCommitsLatestDraft() {
        val adapter = ControllableMarksStorageAdapter()
        withIsolatedController("save2-read", storageAdapter = adapter) { context ->
            try {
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
            } finally {
                adapter.releaseAll()
            }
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

                val newAbsolutePath = outsideDirectory.resolve("move-out.ts").toAbsolutePath().normalize()
                val resolver = IntelliJWorkspaceResolver(context.isolatedProject)
                assertNull(resolver.resolvePath(newAbsolutePath.toString()))
                val outsideVirtualDirectory = refreshLocalPath(outsideDirectory)
                runWriteAction { opened.file.move(context.isolatedProject, outsideVirtualDirectory) }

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
            restoreStaleMarksBeforeSyntheticEvent(context, sourceRelative, originalText)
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
            restoreStaleMarksBeforeSyntheticEvent(context, sourceRelative, originalText)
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
            restoreStaleMarksBeforeSyntheticEvent(context, sourceRelative, originalText)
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

    fun testCleanCommandRetriesTransientTempWriteFailures() {
        val delegate = IntelliJMarkStorageAdapter()
        val tempWriteAttempts = AtomicInteger(0)
        val adapter = object : MarksStorageAdapter by delegate {
            override fun writeText(filePath: Path, content: String) {
                if (filePath.fileName.toString().endsWith(".tmp")) {
                    val attempt = tempWriteAttempts.incrementAndGet()
                    if (attempt <= 2) {
                        throw IOException("simulated temporary write failure $attempt")
                    }
                }
                delegate.writeText(filePath, content)
            }
        }
        withIsolatedController("clean-write-retry", storageAdapter = adapter) { context ->
            val sourceRelative = "src/clean-retry.ts"
            writeIsolatedSource(context.isolatedRoot, sourceRelative, "alpha\nbeta\n")
            val opened = openIsolatedEditor(context, sourceRelative)
            waitFor { context.controller.documentStateForTest(opened.file) == DocumentState.CLEAN }

            selectLines(opened.editor, 0, 0)
            context.controller.markSelection(opened.editor, MarkState.REVIEWED)

            waitFor(timeoutSeconds = 10) {
                readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks?.singleOrNull()?.startLine == 0
            }
            assertEquals(3, tempWriteAttempts.get())
            assertFalse(context.controller.hasDraftForTest(opened.file))
        }
    }

    fun testTimerRecoveryAfterCorruptMarksAcceleratesPendingCommitRetry() {
        val manualScheduler = ManualMarksRetryScheduler()
        try {
            val delegate = IntelliJMarkStorageAdapter()
            val failTempWrites = AtomicBoolean(true)
            val adapter = object : MarksStorageAdapter by delegate {
                override fun writeText(filePath: Path, content: String) {
                    if (filePath.fileName.toString().endsWith(".tmp") && failTempWrites.get()) {
                        throw IOException("simulated save commit write failure")
                    }
                    delegate.writeText(filePath, content)
                }
            }
            withIsolatedController(
                "timer-recovery-retry",
                storageAdapter = adapter,
                storeFactory = { storeAdapter ->
                    WorkspaceMarksStore(
                        storageAdapter = storeAdapter,
                        logMessage = { message -> Logger.getInstance(ReviewMarkerControllerPlatformTest::class.java).warn(message) },
                        retryDelayMilliseconds = 50L,
                        retryScheduler = manualScheduler,
                    )
                },
            ) { context ->
                val sourceRelative = "src/timer-recovery.ts"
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
                waitFor {
                    context.controller.documentStateForTest(opened.file) == DocumentState.CLEAN &&
                        context.controller.persistedMarksForTest(opened.file).map { it.id } == listOf("m1")
                }

                runDocumentEdit { opened.document.insertString(0, "intro\n") }
                waitFor { context.controller.draftMarksForTest(opened.file)?.singleOrNull()?.startLine == 1 }

                runWriteAction { FileDocumentManager.getInstance().saveDocument(opened.document) }
                waitFor {
                    !context.controller.hasDraftForTest(opened.file) &&
                        context.controller.documentStateForTest(opened.file) == DocumentState.CLEAN
                }
                assertEquals(
                    0,
                    readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks?.singleOrNull()?.startLine,
                )

                val marksPath = context.isolatedRoot.resolve(".human-review-marker/marks.json")
                Files.writeString(marksPath, "{ broken", StandardCharsets.UTF_8)
                assertFalse(context.store.reloadRoot(context.isolatedRoot))
                assertTrue(manualScheduler.pendingCount() >= 1)

                val savedLines = splitSourceTextLines("intro\nalpha\nbeta\n")
                val externalMark = createMark("ext-1", 2, 2, savedLines)
                writeIsolatedMarks(
                    context.isolatedRoot,
                    mapOf(
                        sourceRelative to FileMarks(
                            listOf(
                                createMark("m1", 0, 0, splitSourceTextLines(initialText)),
                                externalMark,
                            ),
                        ),
                    ),
                )

                failTempWrites.set(false)
                assertTrue(manualScheduler.runNext())
                waitForMillis(1_500) {
                    val marks = readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks.orEmpty()
                    marks.map { it.id }.toSet() == setOf("m1", "ext-1") &&
                        marks.firstOrNull { it.id == "m1" }?.startLine == 1 &&
                        marks.firstOrNull { it.id == "ext-1" }?.startLine == 2
                }
                assertEquals(
                    setOf("m1", "ext-1"),
                    context.controller.persistedMarksForTest(opened.file).map { it.id }.toSet(),
                )
            }
        } finally {
            manualScheduler.shutdown()
        }
    }

    private fun waitForMillis(timeoutMillis: Long, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (!condition() && System.nanoTime() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(20)
        }
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        if (!condition()) {
            throw AssertionError("Condition was not satisfied within ${timeoutMillis}ms")
        }
    }

    fun testDisposeRemovesPluginHighlightersWhileProjectRemainsOpen() {
        withIsolatedController("dispose-highlighters") { context ->
            val sourceRelative = "src/dispose-render.ts"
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
            fun pluginHighlighterCount(): Int {
                return opened.editor.markupModel.allHighlighters.count { highlighter ->
                    highlighter.layer == HighlighterLayer.ADDITIONAL_SYNTAX &&
                        highlighter.gutterIconRenderer != null &&
                        highlighter.isValid
                }
            }
            waitFor { pluginHighlighterCount() > 0 }

            ApplicationManager.getApplication().executeOnPooledThread {
                context.controller.dispose()
            }
            waitFor { pluginHighlighterCount() == 0 }
            assertFalse(context.isolatedProject.isDisposed)
        }
    }

    fun testUndoBackToSavedContentWithoutSavingDiscardsDraftAndRestoresMarks() {
        withIsolatedController("undo-to-clean") { context ->
            val sourceRelative = "src/undo-clean.ts"
            val initialText = "alpha\nbeta\n"
            writeIsolatedSource(context.isolatedRoot, sourceRelative, initialText)
            writeIsolatedMarks(
                context.isolatedRoot,
                mapOf(sourceRelative to FileMarks(listOf(createMark("m1", 0, 0, splitSourceTextLines(initialText))))),
            )
            val opened = openIsolatedEditor(context, sourceRelative)
            waitFor { context.controller.documentStateForTest(opened.file) == DocumentState.CLEAN }

            runDocumentEdit { opened.document.replaceString(0, "alpha".length, "gamma") }
            waitFor { context.controller.hasDraftForTest(opened.file) }
            assertEquals(emptyList<Mark>(), context.controller.draftMarksForTest(opened.file))

            val fileEditor = FileEditorManager.getInstance(context.isolatedProject).getEditors(opened.file).first()
            UndoManager.getInstance(context.isolatedProject).undo(fileEditor)
            assertEquals(initialText, opened.document.text)

            waitFor(timeoutSeconds = 5) {
                !context.controller.hasDraftForTest(opened.file) &&
                    context.controller.documentStateForTest(opened.file) == DocumentState.CLEAN &&
                    context.controller.isReconcileIdleForTest()
            }
            val renderedLines = opened.editor.markupModel.allHighlighters
                .filter { it.layer == HighlighterLayer.ADDITIONAL_SYNTAX && it.gutterIconRenderer != null }
                .map { opened.document.getLineNumber(it.startOffset) }
                .sorted()
            assertEquals(listOf(0), renderedLines)

            selectLines(opened.editor, 1, 1)
            context.controller.markSelection(opened.editor, MarkState.QUESTION)
            waitFor {
                readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks?.size == 2 &&
                    !context.controller.hasDraftForTest(opened.file)
            }
        }
    }

    fun testSave2BeforePrecheckRunsChainsCommitAgainstLatestSavedSource() {
        withIsolatedController(
            "save2-precheck-window",
            controllerFactory = { store -> SourceReadGateController(project, store, pauseOnCall = 1) },
        ) { context ->
            val gate = context.controller as SourceReadGateController
            val sourceRelative = "src/save2-precheck.ts"
            val opened = try {
                val initialText = "alpha\nbeta\n"
                writeIsolatedSource(context.isolatedRoot, sourceRelative, initialText)
                writeIsolatedMarks(
                    context.isolatedRoot,
                    mapOf(sourceRelative to FileMarks(listOf(createMark("m1", 0, 0, splitSourceTextLines(initialText))))),
                )
                val openedDocument = openIsolatedEditor(context, sourceRelative)
                waitFor { context.controller.documentStateForTest(openedDocument.file) == DocumentState.CLEAN }

                runDocumentEdit { openedDocument.document.insertString(0, "first\n") }
                waitFor { context.controller.draftMarksForTest(openedDocument.file)?.singleOrNull()?.startLine == 1 }

                runWriteAction { FileDocumentManager.getInstance().saveDocument(openedDocument.document) }
                assertTrue(gate.sourceReadCompletedLatch.await(10, TimeUnit.SECONDS))

                // Save2 completes while Save1's precheck has not even been posted yet.
                runDocumentEdit { openedDocument.document.insertString(0, "second\n") }
                runWriteAction { FileDocumentManager.getInstance().saveDocument(openedDocument.document) }
                assertFalse(FileDocumentManager.getInstance().isDocumentUnsaved(openedDocument.document))
                assertEquals(
                    listOf(0),
                    readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks?.map { it.startLine },
                )
                openedDocument
            } finally {
                gate.releaseSourceReadLatch.countDown()
            }

            waitFor {
                !context.controller.hasDraftForTest(opened.file) &&
                    readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks?.map { it.startLine } == listOf(2)
            }
            val marks = readMarksFileAt(context.isolatedRoot).files.getValue(sourceRelative).marks
            assertEquals("m1", marks.single().id)
            assertEquals(DocumentState.CLEAN, context.controller.documentStateForTest(opened.file))
        }
    }

    fun testSave2DuringPostTransactionSourceReadUsesLatestSavedSourceAtSettle() {
        withIsolatedController(
            "save2-settle-window",
            controllerFactory = { store -> SourceReadGateController(project, store, pauseOnCall = 2) },
        ) { context ->
            val gate = context.controller as SourceReadGateController
            val sourceRelative = "src/save2-settle.ts"
            val opened = try {
                val initialText = "alpha\nbeta\n"
                writeIsolatedSource(context.isolatedRoot, sourceRelative, initialText)
                writeIsolatedMarks(
                    context.isolatedRoot,
                    mapOf(sourceRelative to FileMarks(listOf(createMark("m1", 0, 0, splitSourceTextLines(initialText))))),
                )
                val openedDocument = openIsolatedEditor(context, sourceRelative)
                waitFor { context.controller.documentStateForTest(openedDocument.file) == DocumentState.CLEAN }

                runDocumentEdit { openedDocument.document.insertString(0, "first\n") }
                waitFor { context.controller.draftMarksForTest(openedDocument.file)?.singleOrNull()?.startLine == 1 }

                runWriteAction { FileDocumentManager.getInstance().saveDocument(openedDocument.document) }
                // Pump EDT so the precheck runnable can run; sourceRead still blocks before returning.
                waitFor(timeoutSeconds = 10) { gate.sourceReadCompletedLatch.count == 0L }
                // Save1 already committed line 1 and is now reading latestSourceText.
                assertEquals(
                    listOf(1),
                    readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks?.map { it.startLine },
                )

                runDocumentEdit { openedDocument.document.insertString(0, "second\n") }
                runWriteAction { FileDocumentManager.getInstance().saveDocument(openedDocument.document) }
                assertFalse(FileDocumentManager.getInstance().isDocumentUnsaved(openedDocument.document))
                openedDocument
            } finally {
                gate.releaseSourceReadLatch.countDown()
            }

            waitFor {
                !context.controller.hasDraftForTest(opened.file) &&
                    readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks?.map { it.startLine } == listOf(2)
            }
            val marks = readMarksFileAt(context.isolatedRoot).files.getValue(sourceRelative).marks
            assertEquals("m1", marks.single().id)
            assertEquals(DocumentState.CLEAN, context.controller.documentStateForTest(opened.file))
        }
    }

    fun testClearAllDuringActiveCommitBeforeTransactionIsNotOverwritten() {
        val gateStore = CommitBoundaryGateStore()
        withIsolatedController("clear-during-commit", storeFactory = { gateStore }) { context ->
            val sourceRelative = "src/clear-during-commit.ts"
            val opened = try {
                val initialText = "a\nb\nc\n"
                writeIsolatedSource(context.isolatedRoot, sourceRelative, initialText)
                writeIsolatedMarks(
                    context.isolatedRoot,
                    mapOf(sourceRelative to FileMarks(listOf(createMark("m0", 0, 0, splitSourceTextLines(initialText))))),
                )
                val openedDocument = openIsolatedEditor(context, sourceRelative)
                waitFor { context.controller.documentStateForTest(openedDocument.file) == DocumentState.CLEAN }

                runDocumentEdit { openedDocument.document.insertString(0, "inserted\n") }
                val textNow = openedDocument.document.text
                val cLine = openedDocument.document.getLineNumber(textNow.indexOf("\nc") + 1)
                selectLines(openedDocument.editor, cLine, cLine)
                context.controller.markSelection(openedDocument.editor, MarkState.REVIEWED)
                assertEquals(2, context.controller.draftMarksForTest(openedDocument.file)?.size)

                gateStore.blockCommitEnsure.set(true)
                runWriteAction { FileDocumentManager.getInstance().saveDocument(openedDocument.document) }
                waitFor { gateStore.commitEnsureEntered.count == 0L }
                assertFalse(FileDocumentManager.getInstance().isDocumentUnsaved(openedDocument.document))

                context.controller.clearFileMarks(openedDocument.editor)
                waitFor { readMarksFileAt(context.isolatedRoot).files[sourceRelative] == null }
                openedDocument
            } finally {
                gateStore.releaseAll()
            }

            pumpEventsFor(1000)
            waitFor { context.controller.isReconcileIdleForTest() && !context.controller.hasDraftForTest(opened.file) }
            assertTrue(readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks.isNullOrEmpty())
        }
    }

    fun testCloseAfterRevertBeforeCleanReconcileDoesNotCommitAbandonedDraft() {
        val gateStore = CommitBoundaryGateStore()
        withIsolatedController("revert-close", storeFactory = { gateStore }) { context ->
            val sourceRelative = "src/revert-close.ts"
            val initialText = "one\ntwo\nthree\n"
            writeIsolatedSource(context.isolatedRoot, sourceRelative, initialText)
            writeIsolatedMarks(
                context.isolatedRoot,
                mapOf(sourceRelative to FileMarks(listOf(createMark("m0", 0, 0, splitSourceTextLines(initialText))))),
            )
            val opened = openIsolatedEditor(context, sourceRelative)
            waitFor { context.controller.documentStateForTest(opened.file) == DocumentState.CLEAN }

            runDocumentEdit { opened.document.insertString(0, "changed\n") }
            selectLines(opened.editor, 2, 2)
            context.controller.markSelection(opened.editor, MarkState.REVIEWED)
            assertTrue(context.controller.draftMarksForTest(opened.file)!!.size >= 2)

            gateStore.blockReconcileEnsure.set(true)
            try {
                runWriteAction { FileDocumentManager.getInstance().reloadFromDisk(opened.document) }
                assertFalse(FileDocumentManager.getInstance().isDocumentUnsaved(opened.document))
                waitFor { gateStore.reconcileEnsureEntered.count == 0L }

                runWriteAction { FileEditorManager.getInstance(context.isolatedProject).closeFile(opened.file) }
                pumpEventsFor(1500)
            } finally {
                gateStore.releaseAll()
            }

            pumpEventsFor(500)
            val remaining = readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks.orEmpty()
            assertEquals(listOf("m0"), remaining.map { it.id })
        }
    }

    fun testPruneWaitingOnLockDoesNotDeleteMarksValidForRestoredSource() {
        withIsolatedController("prune-stale-read") { context ->
            val sourceRelative = "src/prune-race.ts"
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
            val file = refreshLocalPath(context.isolatedRoot.resolve(sourceRelative))
            context.store.ensureRootLoaded(context.isolatedRoot)
            assertEquals(2, context.controller.persistedMarksForTest(file).size)

            val lockAcquired = CountDownLatch(1)
            val releaseBlocker = CountDownLatch(1)
            val blocker = Thread {
                context.store.updateFileMarks(context.isolatedRoot, "src/other.ts") { marks ->
                    lockAcquired.countDown()
                    releaseBlocker.await(20, TimeUnit.SECONDS)
                    marks
                }
            }.apply { isDaemon = true; start() }
            assertTrue(lockAcquired.await(5, TimeUnit.SECONDS))

            try {
                val path = context.isolatedRoot.resolve(sourceRelative)
                Files.writeString(path, "gamma\ndelta\n", StandardCharsets.UTF_8)
                runWriteAction { file.refresh(false, false, null) }
                pumpEventsFor(600)
                Files.writeString(path, originalText, StandardCharsets.UTF_8)
                pumpEventsFor(200)
            } finally {
                releaseBlocker.countDown()
            }
            blocker.join(5000)
            pumpEventsFor(800)
            runWriteAction { file.refresh(false, false, null) }
            pumpEventsFor(500)

            val remainingIds = readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks?.map { it.id }?.sorted()
            assertEquals(listOf("keep", "remove"), remainingIds)
        }
    }

    fun testCleanCommandRetryDoesNotWriteToOldPathAfterRename() {
        val firstFailureEntered = CountDownLatch(1)
        val releaseFirstFailure = CountDownLatch(1)
        val failedOnce = AtomicBoolean(false)
        val baseAdapter = IntelliJMarkStorageAdapter()
        val failingOnceAdapter = object : MarksStorageAdapter by baseAdapter {
            override fun writeText(filePath: Path, content: String) {
                if (filePath.fileName.toString().endsWith(".tmp") && failedOnce.compareAndSet(false, true)) {
                    firstFailureEntered.countDown()
                    releaseFirstFailure.await(20, TimeUnit.SECONDS)
                    throw IOException("simulated transient write failure")
                }
                baseAdapter.writeText(filePath, content)
            }
        }
        withIsolatedController("clean-retry-rename", storageAdapter = failingOnceAdapter) { context ->
            val sourceRelative = "src/retry-old.ts"
            val initialText = "alpha\nbeta\n"
            writeIsolatedSource(context.isolatedRoot, sourceRelative, initialText)
            writeIsolatedMarks(
                context.isolatedRoot,
                mapOf(sourceRelative to FileMarks(listOf(createMark("m0", 0, 0, splitSourceTextLines(initialText))))),
            )
            val opened = openIsolatedEditor(context, sourceRelative)
            waitFor { context.controller.documentStateForTest(opened.file) == DocumentState.CLEAN }

            selectLines(opened.editor, 1, 1)
            context.controller.markSelection(opened.editor, MarkState.REVIEWED)
            try {
                assertTrue(firstFailureEntered.await(10, TimeUnit.SECONDS))
                runWriteAction { opened.file.rename(context.isolatedProject, "renamed.ts") }
            } finally {
                releaseFirstFailure.countDown()
            }

            waitFor {
                readMarksFileAt(context.isolatedRoot).files["src/renamed.ts"]?.marks?.map { it.id } == listOf("m0")
            }
            pumpEventsFor(1500)
            val filesAfterRetries = readMarksFileAt(context.isolatedRoot).files
            assertFalse("Old key must not be recreated by a retry: ${filesAfterRetries.keys}", sourceRelative in filesAfterRetries)
            assertEquals(listOf("m0"), filesAfterRetries["src/renamed.ts"]?.marks?.map { it.id })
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

    private fun restoreStaleMarksBeforeSyntheticEvent(
        context: IsolatedControllerContext,
        sourceRelative: String,
        originalText: String,
    ) {
        // The real VFS refresh above emits content-change events that prune stale marks
        // on their own. Drain them first, then restore a stale entry without a VFS write
        // so the test fails unless the synthetic event branch itself triggers pruning.
        pumpEventsFor(800)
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
        context.store.reloadRoot(context.isolatedRoot)
        assertEquals(
            listOf("keep", "remove"),
            context.store.getMarks(context.isolatedRoot, sourceRelative).map { it.id }.sorted(),
        )
        assertEquals(
            listOf("keep", "remove"),
            readMarksFileAt(context.isolatedRoot).files[sourceRelative]?.marks?.map { it.id }?.sorted(),
        )
    }

    private fun withIsolatedController(
        scenarioName: String,
        storageAdapter: MarksStorageAdapter = IntelliJMarkStorageAdapter(),
        storeFactory: (MarksStorageAdapter) -> WorkspaceMarksStore = { adapter ->
            WorkspaceMarksStore(
                adapter,
                logMessage = { message -> Logger.getInstance(ReviewMarkerControllerIsolatedProjectTest::class.java).warn(message) },
            )
        },
        controllerFactory: (WorkspaceMarksStore) -> ReviewMarkerController = { store -> ReviewMarkerController(project, store) },
        body: (IsolatedControllerContext) -> Unit,
    ) {
        val store = storeFactory(storageAdapter)
        val defaultInstance = project.getService(ReviewMarkerController::class.java)
        Disposer.dispose(defaultInstance)

        val createdController = controllerFactory(store)
        val replacementParent = Disposer.newDisposable("hrm-heavy-service-$scenarioName")
        serviceDisposables.add(replacementParent)
        createdControllers.add(createdController)
        replaceProjectServiceInstance(project, createdController, replacementParent)
        body(IsolatedControllerContext(project, rootDirectory, store, createdController))
    }

    private fun replaceProjectServiceInstance(
        project: Project,
        controller: ReviewMarkerController,
        parentDisposable: com.intellij.openapi.Disposable,
    ) {
        // ServiceContainerUtil is Kotlin-internal but exposes public JVM methods.
        val utilityClass = Class.forName("com.intellij.testFramework.ServiceContainerUtil")
        val method = utilityClass.getMethod(
            "replaceService",
            com.intellij.openapi.components.ComponentManager::class.java,
            Class::class.java,
            Any::class.java,
            com.intellij.openapi.Disposable::class.java,
        )
        method.invoke(null, project, ReviewMarkerController::class.java, controller, parentDisposable)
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
    ) : WorkspaceMarksStore(
        IntelliJMarkStorageAdapter(),
        logMessage = { message -> Logger.getInstance(GatedWorkspaceMarksStore::class.java).warn(message) },
    ) {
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

    private class CommitBoundaryGateStore : WorkspaceMarksStore(
        IntelliJMarkStorageAdapter(),
        logMessage = { message -> Logger.getInstance(CommitBoundaryGateStore::class.java).warn(message) },
    ) {
        val blockReconcileEnsure = AtomicBoolean(false)
        val blockCommitEnsure = AtomicBoolean(false)
        val reconcileEnsureEntered = CountDownLatch(1)
        val commitEnsureEntered = CountDownLatch(1)
        private val releaseLatch = CountDownLatch(1)

        fun releaseAll() {
            releaseLatch.countDown()
        }

        override fun ensureRootLoaded(rootDirectory: Path) {
            val stack = Thread.currentThread().stackTrace
            if (
                blockReconcileEnsure.get() &&
                stack.any { it.className.contains("ReviewMarkerController") && it.methodName.contains("scheduleReconcile") }
            ) {
                reconcileEnsureEntered.countDown()
                releaseLatch.await(30, TimeUnit.SECONDS)
            }
            if (
                blockCommitEnsure.get() &&
                stack.any { it.className.contains("ReviewMarkerController") && it.methodName.contains("startCommitTransaction") }
            ) {
                commitEnsureEntered.countDown()
                releaseLatch.await(30, TimeUnit.SECONDS)
            }
            super.ensureRootLoaded(rootDirectory)
        }
    }

    private class SourceReadGateController(
        project: Project,
        store: WorkspaceMarksStore,
        private val pauseOnCall: Int,
    ) : ReviewMarkerController(project, store) {
        private val readCalls = AtomicInteger(0)
        val sourceReadCompletedLatch = CountDownLatch(1)
        val releaseSourceReadLatch = CountDownLatch(1)

        override fun readSavedSourceText(file: VirtualFile, resolved: ResolvedWorkspaceFile): String? {
            val text = super.readSavedSourceText(file, resolved)
            if (text != null && readCalls.incrementAndGet() == pauseOnCall) {
                sourceReadCompletedLatch.countDown()
                releaseSourceReadLatch.await(20, TimeUnit.SECONDS)
            }
            return text
        }
    }
}
