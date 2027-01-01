package io.github.hchasezhang.humanreviewmarker.editor

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileDocumentManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.openapi.wm.IdeFrame
import com.intellij.util.Alarm
import io.github.hchasezhang.humanreviewmarker.core.DocumentState
import io.github.hchasezhang.humanreviewmarker.core.LinePosition
import io.github.hchasezhang.humanreviewmarker.core.LineRange
import io.github.hchasezhang.humanreviewmarker.core.MARKS_DIRECTORY
import io.github.hchasezhang.humanreviewmarker.core.MARKS_FILE_RELATIVE_PATH
import io.github.hchasezhang.humanreviewmarker.core.Mark
import io.github.hchasezhang.humanreviewmarker.core.MarkDraft
import io.github.hchasezhang.humanreviewmarker.core.MarkOperationContext
import io.github.hchasezhang.humanreviewmarker.core.MarkState
import io.github.hchasezhang.humanreviewmarker.core.OpenSourceDocumentSnapshot
import io.github.hchasezhang.humanreviewmarker.core.Selection
import io.github.hchasezhang.humanreviewmarker.core.StaleMarkCleanupInput
import io.github.hchasezhang.humanreviewmarker.core.TextChange
import io.github.hchasezhang.humanreviewmarker.core.applyMarkState
import io.github.hchasezhang.humanreviewmarker.core.clearMarksInRange
import io.github.hchasezhang.humanreviewmarker.core.computeLineChanges
import io.github.hchasezhang.humanreviewmarker.core.isMarksStoragePath
import io.github.hchasezhang.humanreviewmarker.core.mapRelativePathUnderRename
import io.github.hchasezhang.humanreviewmarker.core.mergeMarksOnSave
import io.github.hchasezhang.humanreviewmarker.core.resolveDocumentState
import io.github.hchasezhang.humanreviewmarker.core.selectionToLineRange
import io.github.hchasezhang.humanreviewmarker.core.sha256Prefixed
import io.github.hchasezhang.humanreviewmarker.core.shouldPruneStaleMarks
import io.github.hchasezhang.humanreviewmarker.core.splitSourceTextLines
import io.github.hchasezhang.humanreviewmarker.core.validateMarksAgainstLines
import io.github.hchasezhang.humanreviewmarker.normalizeAbsolutePathForMatching
import io.github.hchasezhang.humanreviewmarker.storage.MarksTransactionStatus
import io.github.hchasezhang.humanreviewmarker.storage.PathRename
import io.github.hchasezhang.humanreviewmarker.storage.WorkspaceMarksStore
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Project-level coordinator for review marks:
 * - resolves workspace files and renders persisted marks on clean editors;
 * - keeps per-document in-memory mark drafts for dirty editors, updated from
 *   document edits and dirty-state commands;
 * - commits drafts to `marks.json` when a saved document returns to clean, and
 *   retries failed commits in the background;
 * - discards drafts for documents that return to clean, are closed, or are
 *   explicitly reverted.
 */
class ReviewMarkerController(private val project: Project) : Disposable {
    private val log = Logger.getInstance(ReviewMarkerController::class.java)
    private val store = WorkspaceMarksStore(
        storageAdapter = IntelliJMarkStorageAdapter(),
        logMessage = { message -> log.warn(message) },
    )
    private val resolver = IntelliJWorkspaceResolver(project)
    private val session = DraftSession()
    private val alarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)
    private val editorStates = ConcurrentHashMap<Editor, EditorRenderState>()
    private val requestedRootLoads = ConcurrentHashMap.newKeySet<Path>()
    private val pendingRetryTasks = ConcurrentHashMap<String, Runnable>()
    private val committingKeys = ConcurrentHashMap.newKeySet<String>()
    private val activeSaveCommits = ConcurrentHashMap.newKeySet<ActiveSaveCommit>()
    private val reconcileInFlight = ConcurrentHashMap.newKeySet<String>()
    private val reconcileRequested = ConcurrentHashMap.newKeySet<String>()
    private val pendingPreChanges =
        Collections.synchronizedMap(IdentityHashMap<Document, PendingPreChange>())
    private val deferredCloseDocuments = ConcurrentHashMap<String, Document>()
    private val pendingDeleteTasks = ConcurrentHashMap<String, Runnable>()
    private val workspaceSweepInFlight = AtomicBoolean(false)
    private val workspaceSweepCompletedCount = AtomicLong(0)
    private val reconcileAppliedCount = AtomicLong(0)
    private val disposed = AtomicBoolean(false)

    init {
        registerEventListeners()
        ApplicationManager.getApplication().invokeLater {
            if (disposed.get() || project.isDisposed) {
                return@invokeLater
            }
            refreshAllEditors()
            reconcileAllOpenDocuments()
            refreshWorkspaceState()
        }
    }

    fun markSelection(editor: Editor, state: MarkState) {
        runOnEdt { executeEditorCommand(editor, MarkCommand.MarkSelection(state)) }
    }

    fun clearSelection(editor: Editor) {
        runOnEdt { executeEditorCommand(editor, MarkCommand.ClearSelection) }
    }

    fun clearFileMarks(editor: Editor) {
        runOnEdt { executeEditorCommand(editor, MarkCommand.ClearAll) }
    }

    fun clearMarkBlock(editor: Editor, mark: Mark) {
        runOnEdt {
            executeEditorCommand(
                editor,
                MarkCommand.ClearBlock(LineRange(mark.startLine, mark.endLine)),
            )
        }
    }

    override fun dispose() {
        if (!disposed.compareAndSet(false, true)) {
            return
        }
        for (task in pendingRetryTasks.values.toList()) {
            alarm.cancelRequest(task)
        }
        pendingRetryTasks.clear()
        alarm.cancelAllRequests()
        session.clear()
        store.dispose()
        editorStates.clear()
        pendingPreChanges.clear()
        deferredCloseDocuments.clear()
        pendingDeleteTasks.clear()
        committingKeys.clear()
        activeSaveCommits.clear()
        reconcileInFlight.clear()
        reconcileRequested.clear()
    }

    private fun registerEventListeners() {
        val application = ApplicationManager.getApplication()
        val editorFactory = EditorFactory.getInstance()
        editorFactory.eventMulticaster.addDocumentListener(
            object : DocumentListener {
                override fun beforeDocumentChange(event: DocumentEvent) {
                    handleBeforeDocumentChange(event)
                }

                override fun documentChanged(event: DocumentEvent) {
                    handleDocumentChanged(event)
                }
            },
            this,
        )
        editorFactory.addEditorFactoryListener(
            object : EditorFactoryListener {
                override fun editorCreated(event: EditorFactoryEvent) {
                    handleEditorCreated(event.editor)
                }

                override fun editorReleased(event: EditorFactoryEvent) {
                    handleEditorReleased(event.editor)
                }
            },
            this,
        )
        project.messageBus.connect(this).subscribe(
            FileDocumentManagerListener.TOPIC,
            object : FileDocumentManagerListener {
                override fun fileContentReloaded(file: VirtualFile, document: Document) {
                    val filePath = file.path
                    application.invokeLater {
                        if (disposed.get() || project.isDisposed) {
                            return@invokeLater
                        }
                        scheduleReconcile(document)
                        renderEditorsForDocument(document)
                        scheduleSourcePruneForPath(filePath)
                    }
                }

                override fun unsavedDocumentDropped(document: Document) {
                    val file = runWithReadAccess {
                        FileDocumentManager.getInstance().getFile(document)
                    } ?: return
                    handleSavedSourceFile(file)
                }
            },
        )
        application.messageBus.connect(this).subscribe(
            VirtualFileManager.VFS_CHANGES,
            object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    if (disposed.get() || events.isEmpty()) {
                        return
                    }
                    for (event in events) {
                        dispatchVfsEvent(event)
                    }
                }
            },
        )
        application.messageBus.connect(this).subscribe(
            ApplicationActivationListener.TOPIC,
            object : ApplicationActivationListener {
                override fun applicationActivated(ideFrame: IdeFrame) {
                    application.invokeLater {
                        if (disposed.get() || project.isDisposed) {
                            return@invokeLater
                        }
                        triggerPendingCommitRetriesNow()
                        refreshWorkspaceState()
                    }
                }
            },
        )
    }

    private fun runOnEdt(action: () -> Unit) {
        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) {
            action()
        } else {
            application.invokeLater(action)
        }
    }

    private fun <T> runWithReadAccess(action: () -> T): T {
        val application = ApplicationManager.getApplication()
        if (application.isReadAccessAllowed || application.isWriteAccessAllowed) {
            return action()
        }
        return application.runReadAction(Computable { action() })
    }

    private fun fileKeyOf(resolved: ResolvedWorkspaceFile): String {
        return fileKeyOf(resolved.rootDirectory, resolved.relativePath)
    }

    private fun fileKeyOf(rootDirectory: Path, relativePath: String): String {
        return rootDirectory.resolve(relativePath).normalize().toString()
    }

    private fun absolutePathKey(rootDirectory: Path, relativePath: String): String {
        return normalizeAbsolutePathForMatching(fileKeyOf(rootDirectory, relativePath))
    }

    private fun describeError(error: Throwable): String {
        return error.message ?: error.javaClass.simpleName
    }

    // region Document events

    private fun handleBeforeDocumentChange(event: DocumentEvent) {
        if (disposed.get()) {
            return
        }
        val document = event.document
        val offset = event.offset
        val oldLength = event.oldLength
        if (offset < 0 || offset > document.textLength) {
            return
        }
        val endOffset = (offset + oldLength).coerceAtMost(document.textLength)
        val startLine = document.getLineNumber(offset)
        val endLine = document.getLineNumber(endOffset)
        pendingPreChanges[document] = PendingPreChange(
            offset = offset,
            oldLength = oldLength,
            startLine = startLine,
            startCharacter = offset - document.getLineStartOffset(startLine),
            endLine = endLine,
            endCharacter = endOffset - document.getLineStartOffset(endLine),
        )
    }

    private fun handleDocumentChanged(event: DocumentEvent) {
        if (disposed.get() || project.isDisposed) {
            return
        }
        val document = event.document
        val pending = pendingPreChanges.remove(document)
        if (event.oldLength == 0 && event.newLength == 0) {
            return
        }
        val file = FileDocumentManager.getInstance().getFile(document) ?: return
        if (!file.isValid || file.isDirectory) {
            return
        }
        val change = buildTextChange(document, event, pending) ?: return
        val resolved = runWithReadAccess { resolver.resolve(file) } ?: return
        val key = fileKeyOf(resolved)
        if (store.isRootLoaded(resolved.rootDirectory)) {
            session.applyDocumentChange(key, listOf(change), documentTextLines(document)) {
                store.getMarks(resolved.rootDirectory, resolved.relativePath)
            }
            session.setState(key, DocumentState.DIRTY)
            renderEditorsForDocument(document)
        } else {
            requestRootLoad(resolved.rootDirectory)
        }
        scheduleReconcile(document)
    }

    private fun buildTextChange(
        document: Document,
        event: DocumentEvent,
        pending: PendingPreChange?,
    ): TextChange? {
        val newText = event.newFragment.toString()
        if (pending != null && pending.offset == event.offset && pending.oldLength == event.oldLength) {
            return TextChange(
                startLine = pending.startLine,
                startCharacter = pending.startCharacter,
                endLine = pending.endLine,
                endCharacter = pending.endCharacter,
                text = newText,
            )
        }
        val offset = event.offset
        if (offset < 0 || offset > document.textLength) {
            return null
        }
        val startLine = document.getLineNumber(offset)
        val startPosition = LinePosition(
            line = startLine,
            character = offset - document.getLineStartOffset(startLine),
        )
        return textChangeFromFragments(startPosition, event.oldFragment.toString(), newText)
    }

    /**
     * Lazy line view over the current document text so draft updates only read
     * the lines covered by marks instead of copying the whole document.
     */
    private fun documentTextLines(document: Document): List<String> {
        return object : AbstractList<String>() {
            override val size: Int
                get() = document.lineCount

            override fun get(index: Int): String {
                val start = document.getLineStartOffset(index)
                val end = document.getLineEndOffset(index)
                val effectiveStart = if (
                    index == 0 && end > start && document.immutableCharSequence[start] == '\uFEFF'
                ) {
                    start + 1
                } else {
                    start
                }
                return document.immutableCharSequence.subSequence(effectiveStart, end).toString()
            }
        }
    }

    // endregion

    // region Reconciliation

    private fun reconcileAllOpenDocuments() {
        val seenDocuments = HashSet<Document>()
        for (editor in EditorFactory.getInstance().allEditors) {
            if (editor.project == project && !editor.isViewer && seenDocuments.add(editor.document)) {
                scheduleReconcile(editor.document)
            }
        }
    }

    /**
     * Recomputes the clean/dirty state of an open document from the persisted
     * source text, discards drafts that are no longer dirty, and aligns drafts
     * for dirty documents that have none. Passes for one file are serialized
     * and coalesced so edits made during a pass trigger exactly one follow-up.
     */
    private fun scheduleReconcile(document: Document) {
        if (disposed.get() || project.isDisposed) {
            return
        }
        val application = ApplicationManager.getApplication()
        if (!application.isDispatchThread) {
            application.invokeLater { scheduleReconcile(document) }
            return
        }
        val file = FileDocumentManager.getInstance().getFile(document) ?: return
        if (!file.isValid || file.isDirectory) {
            return
        }
        val resolved = runWithReadAccess { resolver.resolve(file) } ?: return
        val key = fileKeyOf(resolved)
        if (!reconcileInFlight.add(key)) {
            reconcileRequested.add(key)
            return
        }
        val bufferText = document.text
        val modificationStamp = document.modificationStamp
        val isUnsaved = FileDocumentManager.getInstance().isDocumentUnsaved(document)
        val hasDraft = session.draftFor(key) != null
        val pendingSnapshot = session.pendingCommitFor(key)
        application.executeOnPooledThread {
            val sourceText = if (disposed.get() || project.isDisposed) {
                null
            } else {
                try {
                    runWithReadAccess { VfsUtilCore.loadText(file) }
                } catch (error: Exception) {
                    log.warn(
                        "Failed to read source file ${resolved.relativePath}: ${describeError(error)}",
                    )
                    null
                }
            }
            if (sourceText == null) {
                application.invokeLater { finishReconcile(key, document) }
                return@executeOnPooledThread
            }
            try {
                store.ensureRootLoaded(resolved.rootDirectory)
            } catch (error: Exception) {
                log.warn(
                    "Failed to load review marks for ${resolved.rootDirectory}: ${describeError(error)}",
                )
                application.invokeLater { finishReconcile(key, document) }
                return@executeOnPooledThread
            }
            val state = resolveDocumentState(isUnsaved, bufferText, sourceText)
            var computedChanges: List<TextChange>? = null
            var bufferLines: List<String>? = null
            if (state == DocumentState.DIRTY && !hasDraft) {
                bufferLines = splitSourceTextLines(bufferText)
                computedChanges = if (pendingSnapshot != null) {
                    computeLineChanges(pendingSnapshot.savedLines, bufferLines)
                } else {
                    computeLineChanges(splitSourceTextLines(sourceText), bufferLines)
                }
            }
            val finalChanges = computedChanges
            val finalBufferLines = bufferLines
            application.invokeLater {
                if (disposed.get() || project.isDisposed) {
                    finishReconcile(key, document)
                    return@invokeLater
                }
                if (document.modificationStamp != modificationStamp) {
                    finishReconcile(key, document, requestAgain = true)
                    return@invokeLater
                }
                val currentResolved = runWithReadAccess { resolver.resolve(file) }
                if (currentResolved == null || fileKeyOf(currentResolved) != key) {
                    finishReconcile(key, document)
                    scheduleReconcile(document)
                    return@invokeLater
                }
                reconcileAppliedCount.incrementAndGet()
                if (state == DocumentState.CLEAN) {
                    session.setState(key, DocumentState.CLEAN)
                    if (!committingKeys.contains(key) && session.draftFor(key) != null) {
                        session.discardDraft(key)
                    }
                    renderEditorsForDocument(document)
                    finishReconcile(key, document)
                    return@invokeLater
                }
                session.setState(key, DocumentState.DIRTY)
                if (session.draftFor(key) == null && finalChanges != null && finalBufferLines != null) {
                    val pendingNow = session.pendingCommitFor(key)
                    val changesToApply = if (pendingNow != null && pendingNow !== pendingSnapshot) {
                        computeLineChanges(pendingNow.savedLines, finalBufferLines)
                    } else {
                        finalChanges
                    }
                    session.applyInitialDraft(
                        key,
                        changesToApply,
                        finalBufferLines,
                        pendingSnapshot,
                    ) {
                        store.getMarks(resolved.rootDirectory, resolved.relativePath)
                    }
                }
                renderEditorsForDocument(document)
                finishReconcile(key, document)
            }
        }
    }

    private fun finishReconcile(key: String, document: Document, requestAgain: Boolean = false) {
        reconcileInFlight.remove(key)
        if (disposed.get() || project.isDisposed) {
            return
        }
        if (requestAgain || reconcileRequested.remove(key)) {
            scheduleReconcile(document)
        }
    }

    // endregion

    // region Rendering

    private fun handleEditorCreated(editor: Editor) {
        if (editor.isViewer || editor.project != project) {
            return
        }
        renderEditor(editor)
        scheduleReconcile(editor.document)
    }

    private fun handleEditorReleased(editor: Editor) {
        editorStates.remove(editor)
        if (disposed.get()) {
            return
        }
        val document = editor.document
        val stillOpen = EditorFactory.getInstance().allEditors.any { other ->
            other !== editor && other.document === document
        }
        if (stillOpen) {
            return
        }
        val cleanup: () -> Unit = {
            if (!disposed.get() && !project.isDisposed) {
                val file = runWithReadAccess { FileDocumentManager.getInstance().getFile(document) }
                if (file != null && file.isValid && !file.isDirectory) {
                    val resolved = runWithReadAccess { resolver.resolve(file) }
                    if (resolved != null) {
                        val key = fileKeyOf(resolved)
                        val hasDraft = session.draftFor(key) != null
                        if (committingKeys.contains(key)) {
                            if (hasDraft) {
                                deferredCloseDocuments[key] = document
                            } else {
                                session.clearDocument(key)
                                reconcileRequested.remove(key)
                            }
                        } else if (
                            hasDraft &&
                            !FileDocumentManager.getInstance().isDocumentUnsaved(document)
                        ) {
                            deferredCloseDocuments[key] = document
                            startSaveCommit(file, resolved, key)
                            if (!committingKeys.contains(key)) {
                                deferredCloseDocuments.remove(key)
                                session.clearDocument(key)
                                reconcileRequested.remove(key)
                            }
                        } else {
                            session.clearDocument(key)
                            reconcileRequested.remove(key)
                        }
                    }
                }
            }
            pendingPreChanges.remove(document)
        }
        runOnEdt(cleanup)
    }

    private fun renderEditorsForDocument(document: Document) {
        if (disposed.get() || project.isDisposed) {
            return
        }
        for (editor in EditorFactory.getInstance().allEditors) {
            if (editor.project == project && editor.document === document) {
                renderEditor(editor)
            }
        }
    }

    private fun refreshAllEditors() {
        if (disposed.get() || project.isDisposed) {
            return
        }
        for (editor in EditorFactory.getInstance().allEditors) {
            if (editor.project == project) {
                renderEditor(editor)
            }
        }
    }

    private fun renderEditor(editor: Editor) {
        if (disposed.get()) {
            return
        }
        if (editor.isViewer || editor.project != project) {
            clearEditorHighlighters(editor)
            return
        }
        val resolved = resolveEditorFile(editor)
        if (resolved == null) {
            clearEditorHighlighters(editor)
            return
        }
        requestRootLoad(resolved.rootDirectory)

        val document = editor.document
        val key = fileKeyOf(resolved)
        val persistedMarks = store.getMarks(resolved.rootDirectory, resolved.relativePath)
        val sourceMarks = if (session.stateFor(key) == DocumentState.DIRTY) {
            session.draftFor(key)?.marks ?: persistedMarks
        } else {
            persistedMarks
        }
        val validMarks = validateMarksAgainstDocument(document, sourceMarks)
        val previousState = editorStates[editor]
        if (
            previousState != null &&
            previousState.marks == validMarks &&
            previousState.highlighters.all { it.isValid }
        ) {
            return
        }

        clearEditorHighlighters(editor)
        val created = mutableListOf<RangeHighlighter>()
        for (mark in validMarks) {
            val highlighters = MarkDecorations.createHighlighters(editor, mark) {
                clearMarkBlock(editor, mark)
            }
            created.addAll(highlighters)
        }
        editorStates[editor] = EditorRenderState(validMarks, created)
    }

    private fun clearEditorHighlighters(editor: Editor) {
        val state = editorStates.remove(editor)
        if (state != null) {
            val markupModel = editor.markupModel
            for (highlighter in state.highlighters) {
                markupModel.removeHighlighter(highlighter)
            }
        }
    }

    private fun validateMarksAgainstDocument(document: Document, marks: List<Mark>): List<Mark> {
        val lineCount = document.lineCount
        return marks
            .filter { mark ->
                mark.startLine >= 0 &&
                    mark.endLine >= mark.startLine &&
                    mark.endLine < lineCount &&
                    hashDocumentLines(document, mark.startLine, mark.endLine) == mark.textHash
            }
            .map { it.copy() }
    }

    private fun hashDocumentLines(document: Document, startLine: Int, endLine: Int): String {
        val text = document.immutableCharSequence
        val builder = StringBuilder()
        for (line in startLine..endLine) {
            if (line > startLine) {
                builder.append('\n')
            }
            val lineStart = document.getLineStartOffset(line)
            val lineEnd = document.getLineEndOffset(line)
            val effectiveStart = if (line == 0 && lineEnd > lineStart && text[lineStart] == '\uFEFF') {
                lineStart + 1
            } else {
                lineStart
            }
            builder.append(text, effectiveStart, lineEnd)
        }
        return sha256Prefixed(builder.toString())
    }

    private fun resolveEditorFile(editor: Editor): ResolvedWorkspaceFile? {
        val application = ApplicationManager.getApplication()
        return application.runReadAction(
            Computable { resolveEditorFileInReadAction(editor) },
        )
    }

    private fun resolveEditorFileInReadAction(editor: Editor): ResolvedWorkspaceFile? {
        val document = editor.document
        val file = FileDocumentManager.getInstance().getFile(document) ?: return null
        if (!file.isValid || file.isDirectory) {
            return null
        }
        return resolver.resolve(file)
    }

    private fun requestRootLoad(rootDirectory: Path) {
        if (disposed.get() || project.isDisposed) {
            return
        }
        if (!requestedRootLoads.add(rootDirectory)) {
            return
        }
        val application = ApplicationManager.getApplication()
        application.executeOnPooledThread {
            if (disposed.get() || project.isDisposed) {
                requestedRootLoads.remove(rootDirectory)
                return@executeOnPooledThread
            }
            try {
                store.ensureRootLoaded(rootDirectory)
            } catch (error: Exception) {
                requestedRootLoads.remove(rootDirectory)
                log.warn("Failed to load review marks for $rootDirectory", error)
                return@executeOnPooledThread
            }
            if (disposed.get() || project.isDisposed) {
                return@executeOnPooledThread
            }
            application.invokeLater {
                if (disposed.get() || project.isDisposed) {
                    return@invokeLater
                }
                refreshAllEditors()
            }
        }
    }

    // endregion

    // region Multi-IDE sync and external cleanup

    private fun dispatchVfsEvent(event: VFileEvent) {
        when (event) {
            is VFileContentChangeEvent -> {
                if (event.isFromSave) {
                    handleSavedSourceFile(event.file)
                } else {
                    scheduleSourcePruneForPath(event.path)
                }
            }
            is VFileCreateEvent -> scheduleStorageReloadForPath(event.path)
            is VFileDeleteEvent -> scheduleDeleteEventForPath(event.path)
            is VFilePropertyChangeEvent -> {
                if (event.isRename) {
                    handlePathRename(event.oldPath, event.newPath, fromRefresh = event.isFromRefresh())
                }
            }
            is VFileMoveEvent -> handlePathRename(event.oldPath, event.newPath, fromRefresh = event.isFromRefresh())
        }
    }

    private fun isTrackedStoragePath(relativePath: String): Boolean {
        return relativePath == MARKS_FILE_RELATIVE_PATH || relativePath == MARKS_DIRECTORY
    }

    private fun scheduleStorageReloadForPath(rawPath: String) {
        val application = ApplicationManager.getApplication()
        application.invokeLater {
            if (disposed.get() || project.isDisposed) {
                return@invokeLater
            }
            val resolved = runWithReadAccess { resolver.resolvePath(rawPath) } ?: return@invokeLater
            if (isTrackedStoragePath(resolved.relativePath)) {
                reloadRootInBackground(resolved.rootDirectory)
            }
        }
    }

    private fun reloadRootInBackground(rootDirectory: Path) {
        val application = ApplicationManager.getApplication()
        application.executeOnPooledThread {
            if (disposed.get() || project.isDisposed) {
                return@executeOnPooledThread
            }
            val changed = try {
                store.reloadRoot(rootDirectory)
            } catch (error: Exception) {
                log.warn("Failed to reload review marks for $rootDirectory: ${describeError(error)}")
                false
            }
            application.invokeLater {
                if (disposed.get() || project.isDisposed) {
                    return@invokeLater
                }
                if (changed) {
                    triggerPendingCommitRetriesNow()
                }
                refreshAllEditors()
            }
        }
    }

    private fun scheduleSourcePruneForPath(rawPath: String) {
        val application = ApplicationManager.getApplication()
        application.invokeLater {
            if (disposed.get() || project.isDisposed) {
                return@invokeLater
            }
            val resolved = runWithReadAccess { resolver.resolvePath(rawPath) } ?: return@invokeLater
            if (isTrackedStoragePath(resolved.relativePath)) {
                reloadRootInBackground(resolved.rootDirectory)
                return@invokeLater
            }
            if (isMarksStoragePath(resolved.relativePath)) {
                return@invokeLater
            }
            application.executeOnPooledThread {
                if (disposed.get() || project.isDisposed) {
                    return@executeOnPooledThread
                }
                val removedCount = pruneStaleMarksForSource(resolved.rootDirectory, resolved.relativePath)
                if (removedCount > 0) {
                    application.invokeLater {
                        if (!disposed.get() && !project.isDisposed) {
                            refreshAllEditors()
                        }
                    }
                }
            }
        }
    }

    private fun scheduleDeleteEventForPath(rawPath: String) {
        val application = ApplicationManager.getApplication()
        application.invokeLater {
            if (disposed.get() || project.isDisposed) {
                return@invokeLater
            }
            val resolved = runWithReadAccess { resolver.resolvePath(rawPath) } ?: return@invokeLater
            if (isTrackedStoragePath(resolved.relativePath)) {
                reloadRootInBackground(resolved.rootDirectory)
                return@invokeLater
            }
            if (isMarksStoragePath(resolved.relativePath)) {
                return@invokeLater
            }
            scheduleSourceDeletionCleanup(resolved, requireMissing = true)
        }
    }

    private fun scheduleSourceDeletionCleanup(
        resolved: ResolvedWorkspaceFile,
        requireMissing: Boolean,
    ) {
        val application = ApplicationManager.getApplication()
        val absoluteKey = absolutePathKey(resolved.rootDirectory, resolved.relativePath)
        val task = object : Runnable {
            override fun run() {
                pendingDeleteTasks.remove(absoluteKey, this)
                if (disposed.get() || project.isDisposed) {
                    return
                }
                if (requireMissing) {
                    val sourcePath = resolved.rootDirectory.resolve(resolved.relativePath)
                    if (Files.exists(sourcePath)) {
                        return
                    }
                }
                if (committingKeys.contains(fileKeyOf(resolved))) {
                    return
                }
                val status = try {
                    store.deleteFileMarks(resolved.rootDirectory, resolved.relativePath)
                } catch (error: Exception) {
                    log.warn(
                        "Failed to delete review marks for ${resolved.relativePath}: ${describeError(error)}",
                    )
                    return
                }
                if (status == MarksTransactionStatus.WRITTEN) {
                    application.invokeLater {
                        if (!disposed.get() && !project.isDisposed) {
                            refreshAllEditors()
                        }
                    }
                }
            }
        }
        pendingDeleteTasks.put(absoluteKey, task)?.let { previous -> alarm.cancelRequest(previous) }
        alarm.addRequest(task, DELETED_SOURCE_SETTLE_MILLISECONDS)
    }

    private fun handlePathRename(oldPath: String, newPath: String, fromRefresh: Boolean) {
        val application = ApplicationManager.getApplication()
        if (!application.isDispatchThread) {
            application.invokeLater { handlePathRename(oldPath, newPath, fromRefresh) }
            return
        }
        if (disposed.get() || project.isDisposed) {
            return
        }
        val oldResolved = runWithReadAccess { resolver.resolvePath(oldPath) }
        val newResolved = runWithReadAccess { resolver.resolvePath(newPath) }
        val oldIsStorage = oldResolved != null && isMarksStoragePath(oldResolved.relativePath)
        val newIsStorage = newResolved != null && isMarksStoragePath(newResolved.relativePath)
        if (oldIsStorage || newIsStorage) {
            val rootsToReload = LinkedHashSet<Path>()
            if (oldResolved != null && isTrackedStoragePath(oldResolved.relativePath)) {
                rootsToReload.add(oldResolved.rootDirectory)
            }
            if (newResolved != null && isTrackedStoragePath(newResolved.relativePath)) {
                rootsToReload.add(newResolved.rootDirectory)
            }
            for (rootDirectory in rootsToReload) {
                reloadRootInBackground(rootDirectory)
            }
            return
        }
        if (fromRefresh) {
            val previousResolved = oldResolved ?: return
            if (isMarksStoragePath(previousResolved.relativePath)) {
                return
            }
            pendingDeleteTasks.remove(
                absolutePathKey(previousResolved.rootDirectory, previousResolved.relativePath),
            )?.let { task -> alarm.cancelRequest(task) }
            scheduleSourceDeletionCleanup(previousResolved, requireMissing = false)
            return
        }
        if (oldResolved == null || newResolved == null) {
            return
        }
        if (
            oldResolved.rootDirectory == newResolved.rootDirectory &&
            oldResolved.relativePath == newResolved.relativePath
        ) {
            return
        }
        val oldAbsoluteKey = absolutePathKey(oldResolved.rootDirectory, oldResolved.relativePath)
        pendingDeleteTasks.remove(oldAbsoluteKey)?.let { task -> alarm.cancelRequest(task) }
        val rename = PathRename(
            oldRootDirectory = oldResolved.rootDirectory,
            oldRelativePath = oldResolved.relativePath,
            newRootDirectory = newResolved.rootDirectory,
            newRelativePath = newResolved.relativePath,
        )
        val pendingMigrations = session.migrateRenamedPaths(
            DraftPathRename(
                oldRootDirectory = rename.oldRootDirectory,
                oldRelativePath = rename.oldRelativePath,
                newRootDirectory = rename.newRootDirectory,
                newRelativePath = rename.newRelativePath,
            ),
        )
        for (migration in pendingMigrations) {
            cancelPendingRetry(migration.previousKey)
            migration.displacedKey?.let { displacedKey -> cancelPendingRetry(displacedKey) }
        }
        val renameBarrier = CompletableFuture<Unit>()
        migrateActiveCommitState(rename, newResolved.rootVirtualFile, renameBarrier)
        application.executeOnPooledThread {
            try {
                if (!disposed.get() && !project.isDisposed) {
                    store.renamePaths(listOf(rename))
                }
            } catch (error: Exception) {
                log.warn(
                    "Failed to migrate review marks from ${rename.oldRelativePath} to ${rename.newRelativePath}: ${describeError(error)}",
                )
            } finally {
                renameBarrier.complete(Unit)
            }
            application.invokeLater {
                if (disposed.get() || project.isDisposed) {
                    return@invokeLater
                }
                for (migration in pendingMigrations) {
                    schedulePendingCommitRetry(migration.newEntry, 0L)
                }
                refreshAllEditors()
                reconcileAllOpenDocuments()
            }
        }
    }

    /**
     * Redirects active save commits and deferred close entries to the renamed
     * path so in-flight commits write the new location instead of abandoning or
     * writing back to the old path. Active commits wait on [renameBarrier]
     * before writing so the store rename transaction finishes first.
     */
    private fun migrateActiveCommitState(
        rename: PathRename,
        newRootVirtualFile: VirtualFile,
        renameBarrier: CompletableFuture<Unit>,
    ) {
        val oldBase = rename.oldRootDirectory.resolve(rename.oldRelativePath).toAbsolutePath().normalize()
        val newBase = rename.newRootDirectory.resolve(rename.newRelativePath).toAbsolutePath().normalize()
        for (commit in activeSaveCommits.toList()) {
            val mappedKey = mapAbsoluteKeyUnderRename(commit.key, oldBase, newBase) ?: continue
            val mappedRelativePath = mapRelativePathUnderRename(
                commit.resolved.relativePath,
                rename.oldRelativePath,
                rename.newRelativePath,
            ) ?: continue
            val previousKey = commit.key
            commit.key = mappedKey
            commit.resolved = ResolvedWorkspaceFile(
                rootDirectory = rename.newRootDirectory,
                rootVirtualFile = newRootVirtualFile,
                relativePath = mappedRelativePath,
            )
            commit.renameBarrier = renameBarrier
            committingKeys.remove(previousKey)
            committingKeys.add(mappedKey)
        }
        for (key in deferredCloseDocuments.keys.toList()) {
            val mappedKey = mapAbsoluteKeyUnderRename(key, oldBase, newBase) ?: continue
            if (mappedKey == key) {
                continue
            }
            val document = deferredCloseDocuments.remove(key) ?: continue
            deferredCloseDocuments[mappedKey] = document
        }
    }

    private fun refreshWorkspaceState() {
        if (disposed.get() || project.isDisposed) {
            return
        }
        val application = ApplicationManager.getApplication()
        if (!application.isDispatchThread) {
            application.invokeLater { refreshWorkspaceState() }
            return
        }
        if (!workspaceSweepInFlight.compareAndSet(false, true)) {
            return
        }
        val rootDirectories = runWithReadAccess { resolver.contentRootDirectories() }
        application.executeOnPooledThread {
            var reloadedAny = false
            try {
                for (rootDirectory in rootDirectories) {
                    if (disposed.get() || project.isDisposed) {
                        break
                    }
                    val changed = try {
                        store.reloadRoot(rootDirectory)
                    } catch (error: Exception) {
                        log.warn("Failed to reload review marks for $rootDirectory: ${describeError(error)}")
                        false
                    }
                    if (changed) {
                        reloadedAny = true
                    }
                    cleanMissingTrackedSources(rootDirectory)
                    if (disposed.get() || project.isDisposed) {
                        break
                    }
                    pruneTrackedSources(rootDirectory)
                }
            } finally {
                application.invokeLater {
                    workspaceSweepInFlight.set(false)
                    workspaceSweepCompletedCount.incrementAndGet()
                    if (disposed.get() || project.isDisposed) {
                        return@invokeLater
                    }
                    if (reloadedAny) {
                        triggerPendingCommitRetriesNow()
                    }
                    refreshAllEditors()
                }
            }
        }
    }

    private fun cleanMissingTrackedSources(rootDirectory: Path) {
        val trackedPaths = try {
            store.getTrackedFilePaths(rootDirectory)
        } catch (error: Exception) {
            log.warn("Failed to list review marks for $rootDirectory: ${describeError(error)}")
            return
        }
        val missingPaths = mutableListOf<String>()
        for (relativePath in trackedPaths) {
            if (isMarksStoragePath(relativePath)) {
                continue
            }
            if (hasPendingDraftState(fileKeyOf(rootDirectory, relativePath))) {
                continue
            }
            if (!Files.exists(rootDirectory.resolve(relativePath))) {
                missingPaths.add(relativePath)
            }
        }
        if (missingPaths.isEmpty()) {
            return
        }
        val result = try {
            store.deleteFileMarksForPaths(rootDirectory, missingPaths)
        } catch (error: Exception) {
            log.warn("Failed to delete review marks for missing sources in $rootDirectory: ${describeError(error)}")
            return
        }
        if (result.removedMarks > 0) {
            log.info(
                "[review] Removed ${result.removedMarks} mark(s) for ${missingPaths.size} missing source file(s).",
            )
        }
    }

    private fun pruneTrackedSources(rootDirectory: Path) {
        val trackedPaths = try {
            store.getTrackedFilePaths(rootDirectory)
        } catch (error: Exception) {
            log.warn("Failed to list review marks for $rootDirectory: ${describeError(error)}")
            return
        }
        for (relativePath in trackedPaths) {
            if (disposed.get() || project.isDisposed) {
                return
            }
            if (isMarksStoragePath(relativePath)) {
                continue
            }
            pruneStaleMarksForSource(rootDirectory, relativePath)
        }
    }

    private fun pruneStaleMarksForSource(rootDirectory: Path, relativePath: String): Int {
        if (disposed.get() || project.isDisposed) {
            return 0
        }
        if (isMarksStoragePath(relativePath)) {
            return 0
        }
        val key = fileKeyOf(rootDirectory, relativePath)
        if (hasPendingDraftState(key)) {
            return 0
        }
        try {
            store.ensureRootLoaded(rootDirectory)
        } catch (error: Exception) {
            log.warn("Failed to load review marks for $rootDirectory: ${describeError(error)}")
            return 0
        }
        if (store.getMarks(rootDirectory, relativePath).isEmpty()) {
            return 0
        }
        val sourcePath = rootDirectory.resolve(relativePath)
        val virtualFile = findVirtualFileForPath(sourcePath)
        val sourceText = loadSourceTextForPrune(virtualFile, sourcePath) ?: return 0
        if (hasPendingDraftState(key)) {
            return 0
        }
        val documentSnapshot = readOpenDocumentSnapshot(virtualFile)
        val shouldPrune = shouldPruneStaleMarks(
            StaleMarkCleanupInput(
                relativePath = relativePath,
                hasMarks = true,
                document = documentSnapshot?.let { snapshot ->
                    OpenSourceDocumentSnapshot(snapshot.isDirty, snapshot.bufferText, sourceText)
                },
            ),
        )
        if (!shouldPrune) {
            return 0
        }
        var removedCount = 0
        val status = try {
            store.updateFileMarks(rootDirectory, relativePath) { currentMarks ->
                if (disposed.get() || project.isDisposed || hasPendingDraftState(key)) {
                    removedCount = 0
                    return@updateFileMarks currentMarks
                }
                val currentSourceText = loadSourceTextForPrune(virtualFile, sourcePath)
                if (currentSourceText == null || currentSourceText != sourceText) {
                    removedCount = 0
                    return@updateFileMarks currentMarks
                }
                val currentSnapshot = readOpenDocumentSnapshot(virtualFile)
                if (currentSnapshot != null) {
                    val stillPrunable = shouldPruneStaleMarks(
                        StaleMarkCleanupInput(
                            relativePath = relativePath,
                            hasMarks = true,
                            document = OpenSourceDocumentSnapshot(
                                currentSnapshot.isDirty,
                                currentSnapshot.bufferText,
                                currentSourceText,
                            ),
                        ),
                    )
                    if (!stillPrunable) {
                        removedCount = 0
                        return@updateFileMarks currentMarks
                    }
                }
                val sourceLines = splitSourceTextLines(currentSourceText)
                val validMarks = validateMarksAgainstLines(currentMarks, sourceLines)
                removedCount = currentMarks.size - validMarks.size
                validMarks
            }
        } catch (error: Exception) {
            log.warn("Failed to prune review marks for $relativePath: ${describeError(error)}")
            return 0
        }
        if (status != MarksTransactionStatus.WRITTEN || removedCount <= 0) {
            return 0
        }
        log.info("[review] Removed $removedCount mark(s) from $relativePath because the source file changed.")
        return removedCount
    }

    private fun findVirtualFileForPath(path: Path): VirtualFile? {
        return try {
            runWithReadAccess { LocalFileSystem.getInstance().findFileByNioFile(path) }
        } catch (_: Exception) {
            null
        }
    }

    private fun loadSourceTextForPrune(virtualFile: VirtualFile?, sourcePath: Path): String? {
        if (virtualFile != null) {
            val textFromVfs = try {
                runWithReadAccess {
                    if (virtualFile.isValid && !virtualFile.isDirectory) {
                        VfsUtilCore.loadText(virtualFile)
                    } else {
                        null
                    }
                }
            } catch (_: Exception) {
                null
            }
            if (textFromVfs != null) {
                return textFromVfs
            }
        }
        return try {
            if (Files.isRegularFile(sourcePath)) {
                Files.readString(sourcePath, StandardCharsets.UTF_8)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readOpenDocumentSnapshot(virtualFile: VirtualFile?): OpenDocumentSnapshot? {
        if (virtualFile == null) {
            return null
        }
        return runWithReadAccess {
            if (!virtualFile.isValid || virtualFile.isDirectory) {
                return@runWithReadAccess null
            }
            val fileDocumentManager = FileDocumentManager.getInstance()
            val document = fileDocumentManager.getCachedDocument(virtualFile) ?: return@runWithReadAccess null
            OpenDocumentSnapshot(
                isDirty = fileDocumentManager.isDocumentUnsaved(document),
                bufferText = document.text,
            )
        }
    }

    private fun hasPendingDraftState(key: String): Boolean {
        return session.draftFor(key) != null ||
            committingKeys.contains(key) ||
            session.pendingCommitFor(key) != null
    }

    // endregion

    // region Commands

    private sealed interface MarkCommand {
        val requiresSelection: Boolean

        data class MarkSelection(val state: MarkState) : MarkCommand {
            override val requiresSelection: Boolean get() = true
        }

        data object ClearSelection : MarkCommand {
            override val requiresSelection: Boolean get() = true
        }

        data object ClearAll : MarkCommand {
            override val requiresSelection: Boolean get() = false
        }

        data class ClearBlock(val range: LineRange) : MarkCommand {
            override val requiresSelection: Boolean get() = false
        }
    }

    private fun executeEditorCommand(editor: Editor, command: MarkCommand) {
        if (disposed.get() || project.isDisposed) {
            return
        }
        val context = captureEditorContext(editor, requireSelection = command.requiresSelection) ?: return
        val commandRange = when (command) {
            is MarkCommand.ClearBlock -> command.range
            MarkCommand.ClearAll -> null
            else -> context.range ?: return
        }
        val key = fileKeyOf(context.resolved)
        if (isDirtyCommandPath(key, editor.document)) {
            if (session.draftFor(key) != null) {
                applyDraftCommand(key, editor.document, command, context, commandRange)
            } else {
                prepareDraftAndApplyCommand(editor, key, command, context)
            }
            return
        }
        runCleanCommand(key, command, commandRange, context)
    }

    private fun runCleanCommand(
        key: String,
        command: MarkCommand,
        commandRange: LineRange?,
        context: EditorCommandContext,
    ) {
        if (!committingKeys.contains(key)) {
            session.discardDraft(key)
        }
        val pendingCommit = session.pendingCommitFor(key)
        val transform: (List<Mark>, List<String>) -> List<Mark> = { currentMarks, lines ->
            when (command) {
                is MarkCommand.MarkSelection -> {
                    val range = commandRange
                    if (range == null) {
                        currentMarks
                    } else {
                        applyMarkState(
                            currentMarks,
                            lines,
                            range.startLine,
                            range.endLine,
                            command.state,
                            MarkOperationContext(currentTimestamp(), { UUID.randomUUID().toString() }),
                        )
                    }
                }
                MarkCommand.ClearSelection, is MarkCommand.ClearBlock -> {
                    val range = commandRange
                    if (range == null) {
                        currentMarks
                    } else {
                        clearMarksInRange(currentMarks, lines, range.startLine, range.endLine) {
                            UUID.randomUUID().toString()
                        }
                    }
                }
                MarkCommand.ClearAll -> emptyList()
            }
        }
        runCleanStoreCommand(
            key = key,
            context = context,
            pendingCommit = pendingCommit,
            mergePendingDraft = command !is MarkCommand.ClearAll,
            transform = transform,
        )
    }

    private fun isDirtyCommandPath(key: String, document: Document): Boolean {
        return when (session.stateFor(key)) {
            DocumentState.DIRTY -> true
            DocumentState.CLEAN -> false
            null -> FileDocumentManager.getInstance().isDocumentUnsaved(document)
        }
    }

    private fun applyDraftCommand(
        key: String,
        document: Document,
        command: MarkCommand,
        context: EditorCommandContext,
        range: LineRange?,
    ) {
        val lines = context.lines
        val newId = { UUID.randomUUID().toString() }
        when (command) {
            is MarkCommand.MarkSelection -> {
                val targetRange = range ?: return
                session.applyMarkCommand(
                    key,
                    lines,
                    targetRange.startLine,
                    targetRange.endLine,
                    command.state,
                    MarkOperationContext(currentTimestamp(), newId),
                )
            }
            MarkCommand.ClearSelection, is MarkCommand.ClearBlock -> {
                val targetRange = range ?: return
                session.applyClearCommand(
                    key,
                    lines,
                    targetRange.startLine,
                    targetRange.endLine,
                    newId,
                )
            }
            MarkCommand.ClearAll -> session.applyClearAllCommand(key)
        }
        session.setState(key, DocumentState.DIRTY)
        renderEditorsForDocument(document)
        scheduleReconcile(document)
    }

    private fun prepareDraftAndApplyCommand(
        editor: Editor,
        key: String,
        command: MarkCommand,
        context: EditorCommandContext,
    ) {
        val document = editor.document
        val modificationStamp = context.modificationStamp
        val pendingSnapshot = session.pendingCommitFor(key)
        val application = ApplicationManager.getApplication()
        application.executeOnPooledThread {
            if (disposed.get() || project.isDisposed) {
                return@executeOnPooledThread
            }
            try {
                store.ensureRootLoaded(context.resolved.rootDirectory)
            } catch (error: Exception) {
                log.warn(
                    "Failed to load review marks for ${context.resolved.rootDirectory}: ${describeError(error)}",
                )
                application.invokeLater {
                    if (!disposed.get() && !project.isDisposed) {
                        scheduleReconcile(document)
                    }
                }
                return@executeOnPooledThread
            }
            val sourceText = try {
                runWithReadAccess { VfsUtilCore.loadText(context.file) }
            } catch (error: Exception) {
                log.warn(
                    "Failed to read source file ${context.resolved.relativePath}: ${describeError(error)}",
                )
                null
            }
            if (sourceText == null) {
                application.invokeLater {
                    if (!disposed.get() && !project.isDisposed) {
                        scheduleReconcile(document)
                    }
                }
                return@executeOnPooledThread
            }
            val bufferLines = context.lines
            val documentState = resolveDocumentState(context.isDirty, context.bufferText, sourceText)
            val changes = if (documentState == DocumentState.CLEAN) {
                emptyList()
            } else if (pendingSnapshot != null) {
                computeLineChanges(pendingSnapshot.savedLines, bufferLines)
            } else {
                computeLineChanges(splitSourceTextLines(sourceText), bufferLines)
            }
            application.invokeLater {
                if (disposed.get() || project.isDisposed || editor.isDisposed) {
                    return@invokeLater
                }
                if (document.modificationStamp != modificationStamp) {
                    scheduleReconcile(document)
                    return@invokeLater
                }
                val freshContext = captureEditorContext(
                    editor,
                    requireSelection = command.requiresSelection,
                ) ?: return@invokeLater
                if (fileKeyOf(freshContext.resolved) != key) {
                    return@invokeLater
                }
                val effectiveRange = when (command) {
                    is MarkCommand.ClearBlock -> command.range
                    MarkCommand.ClearAll -> null
                    else -> freshContext.range ?: return@invokeLater
                }
                if (documentState == DocumentState.CLEAN) {
                    session.setState(key, DocumentState.CLEAN)
                    runCleanCommand(key, command, effectiveRange, freshContext)
                    return@invokeLater
                }
                if (session.draftFor(key) == null) {
                    session.applyInitialDraft(
                        key,
                        changes,
                        bufferLines,
                        pendingSnapshot,
                    ) {
                        store.getMarks(context.resolved.rootDirectory, context.resolved.relativePath)
                    }
                }
                session.setState(key, DocumentState.DIRTY)
                applyDraftCommand(key, document, command, freshContext, effectiveRange)
            }
        }
    }

    private fun runCleanStoreCommand(
        key: String,
        context: EditorCommandContext,
        pendingCommit: PendingMarkCommit?,
        mergePendingDraft: Boolean,
        transform: (List<Mark>, List<String>) -> List<Mark>,
    ) {
        val application = ApplicationManager.getApplication()
        val pendingDraft = if (mergePendingDraft) pendingCommit?.draft else null
        application.executeOnPooledThread {
            if (disposed.get() || project.isDisposed) {
                return@executeOnPooledThread
            }
            try {
                val isClean = application.runReadAction(
                    Computable { isDocumentCleanOnDisk(context) },
                )
                if (!isClean || disposed.get() || project.isDisposed) {
                    return@executeOnPooledThread
                }
                store.ensureRootLoaded(context.resolved.rootDirectory)
                if (disposed.get() || project.isDisposed) {
                    return@executeOnPooledThread
                }
                val status = store.updateFileMarks(
                    context.resolved.rootDirectory,
                    context.resolved.relativePath,
                ) { currentMarks ->
                    val baseMarks = if (pendingDraft != null) {
                        mergeMarksOnSave(currentMarks, pendingDraft, context.lines)
                    } else {
                        currentMarks
                    }
                    transform(baseMarks, context.lines)
                }
                if (status == MarksTransactionStatus.FAILED) {
                    log.warn("Failed to persist review marks for ${context.resolved.relativePath}")
                    return@executeOnPooledThread
                }
                if (disposed.get() || project.isDisposed) {
                    return@executeOnPooledThread
                }
                application.invokeLater {
                    if (disposed.get() || project.isDisposed) {
                        return@invokeLater
                    }
                    if (pendingCommit != null) {
                        removePendingCommitIfSame(key, pendingCommit)
                    }
                    refreshAllEditors()
                }
            } catch (error: Exception) {
                log.warn(
                    "Failed to apply review marks command for ${context.resolved.relativePath}",
                    error,
                )
            }
        }
    }

    private fun captureEditorContext(editor: Editor, requireSelection: Boolean): EditorCommandContext? {
        if (editor.isViewer) {
            return null
        }
        val application = ApplicationManager.getApplication()
        return application.runReadAction(
            Computable { captureEditorContextInReadAction(editor, requireSelection) },
        )
    }

    private fun captureEditorContextInReadAction(
        editor: Editor,
        requireSelection: Boolean,
    ): EditorCommandContext? {
        val document = editor.document
        val file = FileDocumentManager.getInstance().getFile(document) ?: return null
        if (!file.isValid || file.isDirectory) {
            return null
        }
        val resolved = resolver.resolve(file) ?: return null
        val lineRange = if (requireSelection) {
            val selectionModel = editor.selectionModel
            if (!selectionModel.hasSelection()) {
                return null
            }
            val startPosition = linePositionAt(document, selectionModel.selectionStart)
            val endPosition = linePositionAt(document, selectionModel.selectionEnd)
            selectionToLineRange(Selection(startPosition, endPosition)) ?: return null
        } else {
            null
        }
        val bufferText = document.text
        return EditorCommandContext(
            file = file,
            resolved = resolved,
            bufferText = bufferText,
            lines = splitSourceTextLines(bufferText),
            range = lineRange,
            isDirty = FileDocumentManager.getInstance().isDocumentUnsaved(document),
            modificationStamp = document.modificationStamp,
        )
    }

    private fun linePositionAt(document: Document, offset: Int): LinePosition {
        val line = document.getLineNumber(offset)
        return LinePosition(line, offset - document.getLineStartOffset(line))
    }

    private fun isDocumentCleanOnDisk(context: EditorCommandContext): Boolean {
        val fileDocumentManager = FileDocumentManager.getInstance()
        val document = fileDocumentManager.getDocument(context.file) ?: return false
        val currentDirty = fileDocumentManager.isDocumentUnsaved(document)
        if (currentDirty != context.isDirty) {
            return false
        }
        if (
            document.modificationStamp != context.modificationStamp ||
            document.text != context.bufferText
        ) {
            return false
        }
        val sourceText = try {
            VfsUtilCore.loadText(context.file)
        } catch (_: IOException) {
            return false
        }
        return resolveDocumentState(currentDirty, context.bufferText, sourceText) == DocumentState.CLEAN
    }

    // endregion

    // region Save commit and pending retries

    private fun handleSavedSourceFile(file: VirtualFile) {
        if (disposed.get() || project.isDisposed || !file.isValid || file.isDirectory) {
            return
        }
        val application = ApplicationManager.getApplication()
        application.invokeLater {
            if (disposed.get() || project.isDisposed || !file.isValid) {
                return@invokeLater
            }
            val resolved = runWithReadAccess { resolver.resolve(file) } ?: return@invokeLater
            val key = fileKeyOf(resolved)
            if (session.draftFor(key) == null || committingKeys.contains(key)) {
                return@invokeLater
            }
            startSaveCommit(file, resolved, key)
        }
    }

    private fun startSaveCommit(
        file: VirtualFile,
        resolved: ResolvedWorkspaceFile,
        key: String,
    ) {
        val fileDocumentManager = FileDocumentManager.getInstance()
        val document = runWithReadAccess { fileDocumentManager.getDocument(file) } ?: return
        val draft = session.draftFor(key) ?: return
        val target = ActiveSaveCommit(
            key = key,
            resolved = resolved,
            draft = draft,
            capturedRevision = session.revisionFor(key),
        )
        val capturedModificationStamp = runWithReadAccess { document.modificationStamp }
        val capturedBufferText = runWithReadAccess { document.text }
        if (!runWithReadAccess { fileDocumentManager.isDocumentUnsaved(document) }) {
            session.setState(key, DocumentState.CLEAN)
            refreshAllEditors()
        }
        committingKeys.add(key)
        activeSaveCommits.add(target)
        val application = ApplicationManager.getApplication()
        application.executeOnPooledThread {
            val sourceText = try {
                runWithReadAccess { VfsUtilCore.loadText(file) }
            } catch (error: Exception) {
                log.warn(
                    "Failed to read saved source file ${resolved.relativePath}: ${describeError(error)}",
                )
                null
            }
            if (sourceText == null) {
                application.invokeLater {
                    endActiveSaveCommit(target)
                    if (disposed.get() || project.isDisposed) {
                        return@invokeLater
                    }
                    settleCommitSourceUnavailable(document, target)
                }
                return@executeOnPooledThread
            }
            application.invokeLater {
                if (disposed.get() || project.isDisposed) {
                    endActiveSaveCommit(target)
                    return@invokeLater
                }
                val currentText = runWithReadAccess { document.text }
                val currentModificationStamp = runWithReadAccess { document.modificationStamp }
                val currentUnsaved = runWithReadAccess {
                    fileDocumentManager.isDocumentUnsaved(document)
                }
                val currentKey = target.key
                val unchangedSinceCapture =
                    currentModificationStamp == capturedModificationStamp &&
                        currentText == capturedBufferText
                if (
                    !unchangedSinceCapture ||
                    resolveDocumentState(currentUnsaved, currentText, sourceText) != DocumentState.CLEAN
                ) {
                    session.setState(
                        currentKey,
                        if (session.draftFor(currentKey) != null) DocumentState.DIRTY else DocumentState.CLEAN,
                    )
                    endActiveSaveCommit(target)
                    refreshAllEditors()
                    scheduleReconcile(document)
                    finishDeferredCloseCleanup(currentKey)
                    return@invokeLater
                }
                if (session.revisionFor(currentKey) != target.capturedRevision) {
                    session.discardDraft(currentKey)
                    session.setState(currentKey, DocumentState.CLEAN)
                    endActiveSaveCommit(target)
                    refreshAllEditors()
                    scheduleReconcile(document)
                    finishDeferredCloseCleanup(currentKey)
                    return@invokeLater
                }
                startCommitTransaction(target, sourceText)
            }
        }
    }

    private fun endActiveSaveCommit(target: ActiveSaveCommit) {
        activeSaveCommits.remove(target)
        committingKeys.remove(target.key)
    }

    private fun startCommitTransaction(
        target: ActiveSaveCommit,
        sourceText: String,
    ) {
        val application = ApplicationManager.getApplication()
        application.executeOnPooledThread {
            if (disposed.get() || project.isDisposed) {
                application.invokeLater { endActiveSaveCommit(target) }
                return@executeOnPooledThread
            }
            val savedLines = splitSourceTextLines(sourceText)
            var finalStatus = MarksTransactionStatus.FAILED
            var revisionChanged = false
            for (attempt in 0 until 3) {
                val barrier = target.renameBarrier
                if (barrier != null) {
                    try {
                        barrier.join()
                    } catch (_: Exception) {
                        // Proceed even when the rename transaction failed; the store
                        // transaction still targets the new path.
                    }
                }
                if (disposed.get() || project.isDisposed) {
                    revisionChanged = true
                    break
                }
                val attemptKey = target.key
                val attemptResolved = target.resolved
                var attemptTargetChanged = false
                var attemptRevisionChanged = false
                val attemptStatus = try {
                    store.ensureRootLoaded(attemptResolved.rootDirectory)
                    store.updateFileMarks(attemptResolved.rootDirectory, attemptResolved.relativePath) { currentMarks ->
                        if (disposed.get() || project.isDisposed) {
                            attemptRevisionChanged = true
                            return@updateFileMarks currentMarks
                        }
                        if (target.key != attemptKey || target.resolved != attemptResolved) {
                            attemptTargetChanged = true
                            return@updateFileMarks currentMarks
                        }
                        if (session.revisionFor(attemptKey) != target.capturedRevision) {
                            attemptRevisionChanged = true
                            return@updateFileMarks currentMarks
                        }
                        mergeMarksOnSave(currentMarks, target.draft, savedLines)
                    }
                } catch (error: Exception) {
                    log.warn(
                        "Failed to commit review marks for ${attemptResolved.relativePath}: ${describeError(error)}",
                    )
                    MarksTransactionStatus.FAILED
                }
                if (attemptTargetChanged) {
                    continue
                }
                finalStatus = attemptStatus
                revisionChanged = attemptRevisionChanged
                break
            }
            application.invokeLater {
                endActiveSaveCommit(target)
                if (disposed.get() || project.isDisposed) {
                    return@invokeLater
                }
                settleSaveCommit(target, finalStatus, revisionChanged, sourceText)
            }
        }
    }

    private fun settleSaveCommit(
        target: ActiveSaveCommit,
        status: MarksTransactionStatus,
        revisionChanged: Boolean,
        sourceText: String,
    ) {
        val key = target.key
        val resolved = target.resolved
        val capturedRevision = target.capturedRevision
        if (revisionChanged) {
            session.setState(
                key,
                if (session.draftFor(key) != null) DocumentState.DIRTY else DocumentState.CLEAN,
            )
            refreshAllEditors()
            finishDeferredCloseCleanup(key)
            return
        }
        if (session.revisionFor(key) != capturedRevision) {
            if (status == MarksTransactionStatus.WRITTEN || status == MarksTransactionStatus.UNCHANGED) {
                removePendingCommit(key)
            }
            session.setState(
                key,
                if (session.draftFor(key) != null) DocumentState.DIRTY else DocumentState.CLEAN,
            )
            refreshAllEditors()
            finishDeferredCloseCleanup(key)
            return
        }
        when (status) {
            MarksTransactionStatus.WRITTEN, MarksTransactionStatus.UNCHANGED -> {
                session.discardDraft(key)
                removePendingCommit(key)
                session.setState(key, DocumentState.CLEAN)
                refreshAllEditors()
            }
            MarksTransactionStatus.FAILED -> {
                log.warn(
                    "Failed to commit review marks for ${resolved.relativePath}; scheduling retry.",
                )
                val savedLines = splitSourceTextLines(sourceText)
                session.discardDraft(key)
                session.setState(key, DocumentState.CLEAN)
                cancelPendingRetry(key)
                val entry = session.enqueuePendingCommit(
                    key,
                    resolved.rootDirectory,
                    resolved.relativePath,
                    target.draft,
                    savedLines,
                )
                schedulePendingCommitRetry(entry, COMMIT_RETRY_DELAYS_MILLISECONDS.first())
                refreshAllEditors()
            }
        }
        finishDeferredCloseCleanup(key)
    }

    private fun finishDeferredCloseCleanup(key: String) {
        val document = deferredCloseDocuments.remove(key) ?: return
        if (disposed.get() || project.isDisposed) {
            return
        }
        val stillOpen = EditorFactory.getInstance().allEditors.any { editor ->
            editor.project == project && !editor.isViewer && editor.document === document
        }
        if (stillOpen) {
            return
        }
        session.clearDocument(key)
        reconcileRequested.remove(key)
    }

    private fun settleCommitSourceUnavailable(
        document: Document,
        target: ActiveSaveCommit,
    ) {
        val key = target.key
        if (session.revisionFor(key) == target.capturedRevision) {
            val documentStillUnsaved = FileDocumentManager.getInstance().isDocumentUnsaved(document)
            if (!documentStillUnsaved) {
                session.discardDraft(key)
                session.setState(key, DocumentState.CLEAN)
            } else {
                session.setState(key, DocumentState.DIRTY)
            }
        } else {
            session.setState(
                key,
                if (session.draftFor(key) != null) DocumentState.DIRTY else DocumentState.CLEAN,
            )
        }
        refreshAllEditors()
        finishDeferredCloseCleanup(key)
    }

    private fun schedulePendingCommitRetry(entry: PendingMarkCommit, delayMilliseconds: Long) {
        if (disposed.get() || session.pendingCommitFor(entry.key) !== entry) {
            return
        }
        cancelPendingRetry(entry.key)
        val application = ApplicationManager.getApplication()
        val task = object : Runnable {
            override fun run() {
                pendingRetryTasks.remove(entry.key, this)
                application.invokeLater {
                    if (disposed.get() || project.isDisposed) {
                        return@invokeLater
                    }
                    if (session.pendingCommitFor(entry.key) !== entry) {
                        return@invokeLater
                    }
                    runPendingCommitRetry(entry)
                }
            }
        }
        pendingRetryTasks[entry.key] = task
        alarm.addRequest(task, delayMilliseconds)
    }

    private fun cancelPendingRetry(key: String) {
        pendingRetryTasks.remove(key)?.let { task -> alarm.cancelRequest(task) }
    }

    private fun triggerPendingCommitRetriesNow() {
        if (disposed.get() || project.isDisposed) {
            return
        }
        for (entry in session.pendingCommitsSnapshot()) {
            if (!entry.retryInFlight && session.pendingCommitFor(entry.key) === entry) {
                schedulePendingCommitRetry(entry, 0L)
            }
        }
    }

    private fun runPendingCommitRetry(entry: PendingMarkCommit) {
        if (disposed.get() || entry.retryInFlight) {
            return
        }
        if (session.pendingCommitFor(entry.key) !== entry) {
            return
        }
        entry.retryInFlight = true
        val application = ApplicationManager.getApplication()
        application.executeOnPooledThread {
            if (disposed.get() || project.isDisposed) {
                application.invokeLater { entry.retryInFlight = false }
                return@executeOnPooledThread
            }
            val sourcePath = entry.rootDirectory.resolve(entry.relativePath)
            var sourceMissing = false
            var sourceReadFailed = false
            val sourceFile = try {
                runWithReadAccess {
                    LocalFileSystem.getInstance().findFileByNioFile(sourcePath)
                }
            } catch (_: Exception) {
                null
            }
            if (sourceFile == null || !sourceFile.isValid || sourceFile.isDirectory) {
                sourceMissing = true
            }
            val sourceText: String? = if (sourceFile == null || sourceMissing) {
                null
            } else {
                try {
                    runWithReadAccess { VfsUtilCore.loadText(sourceFile) }
                } catch (_: Exception) {
                    sourceReadFailed = true
                    null
                }
            }
            if (sourceText == null) {
                application.invokeLater {
                    if (disposed.get() || project.isDisposed) {
                        return@invokeLater
                    }
                    entry.retryInFlight = false
                    if (session.pendingCommitFor(entry.key) !== entry) {
                        return@invokeLater
                    }
                    if (sourceMissing) {
                        cancelPendingRetry(entry.key)
                        session.removePendingCommit(entry.key)
                        refreshAllEditors()
                    } else if (sourceReadFailed) {
                        scheduleRetryAfterFailure(entry)
                    }
                }
                return@executeOnPooledThread
            }
            val savedLines = splitSourceTextLines(sourceText)
            val status = try {
                store.ensureRootLoaded(entry.rootDirectory)
                store.updateFileMarks(entry.rootDirectory, entry.relativePath) { currentMarks ->
                    if (disposed.get() || session.pendingCommitFor(entry.key) !== entry) {
                        return@updateFileMarks currentMarks
                    }
                    mergeMarksOnSave(currentMarks, entry.draft, savedLines)
                }
            } catch (error: Exception) {
                log.warn(
                    "Failed to retry review marks commit for ${entry.relativePath}: ${describeError(error)}",
                )
                MarksTransactionStatus.FAILED
            }
            application.invokeLater {
                if (disposed.get() || project.isDisposed) {
                    return@invokeLater
                }
                entry.retryInFlight = false
                if (session.pendingCommitFor(entry.key) !== entry) {
                    return@invokeLater
                }
                if (status == MarksTransactionStatus.WRITTEN || status == MarksTransactionStatus.UNCHANGED) {
                    cancelPendingRetry(entry.key)
                    session.removePendingCommit(entry.key)
                    refreshAllEditors()
                } else {
                    scheduleRetryAfterFailure(entry)
                }
            }
        }
    }

    private fun scheduleRetryAfterFailure(entry: PendingMarkCommit) {
        entry.retryCount += 1
        val nextDelay = COMMIT_RETRY_DELAYS_MILLISECONDS.getOrNull(entry.retryCount)
        if (nextDelay != null) {
            schedulePendingCommitRetry(entry, nextDelay)
        } else {
            log.warn(
                "Review marks commit for ${entry.relativePath} stays pending until focus or marks reload.",
            )
        }
    }

    private fun removePendingCommit(key: String) {
        cancelPendingRetry(key)
        session.removePendingCommit(key)
    }

    private fun removePendingCommitIfSame(key: String, expected: PendingMarkCommit) {
        if (session.pendingCommitFor(key) === expected) {
            cancelPendingRetry(key)
            session.removePendingCommit(key)
        }
    }

    // endregion

    private fun currentTimestamp(): String {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS).toString()
    }

    private data class PendingPreChange(
        val offset: Int,
        val oldLength: Int,
        val startLine: Int,
        val startCharacter: Int,
        val endLine: Int,
        val endCharacter: Int,
    )

    private data class OpenDocumentSnapshot(
        val isDirty: Boolean,
        val bufferText: String,
    )

    private class ActiveSaveCommit(
        @Volatile var key: String,
        @Volatile var resolved: ResolvedWorkspaceFile,
        val draft: MarkDraft,
        val capturedRevision: Long,
    ) {
        @Volatile
        var renameBarrier: CompletableFuture<Unit>? = null
    }

    private data class EditorRenderState(
        val marks: List<Mark>,
        val highlighters: List<RangeHighlighter>,
    )

    private data class EditorCommandContext(
        val file: VirtualFile,
        val resolved: ResolvedWorkspaceFile,
        val bufferText: String,
        val lines: List<String>,
        val range: LineRange?,
        val isDirty: Boolean,
        val modificationStamp: Long,
    )


    internal fun isRootLoadedForTest(file: VirtualFile): Boolean {
        val resolved = runWithReadAccess { resolver.resolve(file) } ?: return false
        return store.isRootLoaded(resolved.rootDirectory)
    }

    internal fun documentStateForTest(file: VirtualFile): DocumentState? {
        val resolved = runWithReadAccess { resolver.resolve(file) } ?: return null
        return session.stateFor(fileKeyOf(resolved))
    }

    internal fun hasDraftForTest(file: VirtualFile): Boolean {
        val resolved = runWithReadAccess { resolver.resolve(file) } ?: return false
        return session.draftFor(fileKeyOf(resolved)) != null
    }

    internal fun draftMarksForTest(file: VirtualFile): List<Mark>? {
        val resolved = runWithReadAccess { resolver.resolve(file) } ?: return null
        return session.draftFor(fileKeyOf(resolved))?.marks
    }

    internal fun reconcileAppliedCountForTest(): Long = reconcileAppliedCount.get()

    internal fun persistedMarksForTest(file: VirtualFile): List<Mark> {
        val resolved = runWithReadAccess { resolver.resolve(file) } ?: return emptyList()
        return store.getMarks(resolved.rootDirectory, resolved.relativePath)
    }

    internal fun refreshWorkspaceStateForTest() {
        refreshWorkspaceState()
    }

    internal fun workspaceSweepCompletedCountForTest(): Long = workspaceSweepCompletedCount.get()

    companion object {
        private val COMMIT_RETRY_DELAYS_MILLISECONDS = longArrayOf(2_000L, 5_000L, 15_000L)
        private const val DELETED_SOURCE_SETTLE_MILLISECONDS = 150L

        fun getInstance(project: Project): ReviewMarkerController = project.service()
    }
}
