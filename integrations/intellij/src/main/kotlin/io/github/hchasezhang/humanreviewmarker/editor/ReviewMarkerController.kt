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
import com.intellij.openapi.roots.ModuleRootEvent
import com.intellij.openapi.roots.ModuleRootListener
import com.intellij.openapi.roots.ProjectRootManager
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
import java.nio.file.attribute.BasicFileAttributes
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
open class ReviewMarkerController @JvmOverloads constructor(
    private val project: Project,
    private val store: WorkspaceMarksStore = createDefaultStore(),
) : Disposable {
    private val log = Logger.getInstance(ReviewMarkerController::class.java)
    private val resolver = IntelliJWorkspaceResolver(project)
    private val session = DraftSession()
    private val alarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)
    private val editorStates = ConcurrentHashMap<Editor, EditorRenderState>()
    private val requestedRootLoads = ConcurrentHashMap.newKeySet<Path>()
    private val pendingRetryTasks = ConcurrentHashMap<String, Runnable>()
    private val activeSaveCommits = ConcurrentHashMap<String, ActiveSaveCommit>()
    private val reconcileInFlight = ConcurrentHashMap.newKeySet<String>()
    private val reconcileRequested = ConcurrentHashMap.newKeySet<String>()
    private val pendingPreChanges =
        Collections.synchronizedMap(IdentityHashMap<Document, PendingPreChange>())
    private val deferredCloseDocuments = HashMap<String, Document>()
    private val pendingDeleteTasks = ConcurrentHashMap<String, Runnable>()

    // Save-handoff markers, document-to-key bindings, and deferred-close maps are mutated on the EDT.
    private val savingDocuments = Collections.newSetFromMap(IdentityHashMap<Document, Boolean>())
    private val savingTimeoutTasks = IdentityHashMap<Document, Runnable>()
    private val documentKeys = IdentityHashMap<Document, String>()

    private val workspaceSweepInFlight = AtomicBoolean(false)
    private val workspaceSweepCompletedCount = AtomicLong(0)
    private val reconcileAppliedCount = AtomicLong(0)
    private val renderExecutionCount = AtomicLong(0)
    private val disposed = AtomicBoolean(false)

    // Render coalescing state below is accessed only on the EDT.
    private var renderFlushScheduled = false
    private var renderAllEditorsPending = false
    private val pendingRenderDocuments = Collections.newSetFromMap(IdentityHashMap<Document, Boolean>())

    @Volatile
    private var cachedContentRootPrefixes: List<String>? = null

    init {
        store.onBackgroundCacheUpdated = {
            ApplicationManager.getApplication().invokeLater {
                if (!disposed.get() && !project.isDisposed) {
                    triggerPendingCommitRetriesNow()
                    refreshAllEditors()
                }
            }
        }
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
        store.onBackgroundCacheUpdated = {}
        store.dispose()
        activeSaveCommits.values.forEach { target -> target.cancelled = true }
        activeSaveCommits.clear()
        runOnEdt {
            editorStates.keys.toList().forEach { editor -> clearEditorHighlighters(editor) }
            editorStates.clear()
            pendingPreChanges.clear()
            deferredCloseDocuments.clear()
            savingDocuments.clear()
            savingTimeoutTasks.clear()
            documentKeys.clear()
            pendingRenderDocuments.clear()
            renderAllEditorsPending = false
            renderFlushScheduled = false
        }
        pendingDeleteTasks.clear()
        reconcileInFlight.clear()
        reconcileRequested.clear()
        cachedContentRootPrefixes = null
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
                override fun beforeDocumentSaving(document: Document) {
                    runOnEdt { beginSaveHandoff(document) }
                }

                override fun fileContentReloaded(file: VirtualFile, document: Document) {
                    val filePath = file.path
                    application.invokeLater {
                        if (disposed.get() || project.isDisposed) {
                            return@invokeLater
                        }
                        cancelSaveHandoff(document)
                        val resolved = runWithReadAccess { resolver.resolve(file) }
                        if (resolved != null && !isCommitActive(fileKeyOf(resolved))) {
                            val key = fileKeyOf(resolved)
                            session.bumpEpoch(key)
                            if (!isDocumentDirtyNow(document)) {
                                session.discardDraft(key)
                                session.setState(key, DocumentState.CLEAN)
                            }
                        }
                        scheduleReconcile(document)
                        renderEditorsForDocument(document)
                        scheduleSourcePruneForPath(filePath)
                    }
                }

                // On platform 2024.2+ this callback fires only from the save path when removing
                // a document from the unsaved set (including identical-content saves where
                // isSaveNeeded == false and no VFS content-change event is emitted), so it is
                // the save-commit trigger for those saves. Revert/external reload goes through
                // fileContentReloaded above, not here.
                override fun unsavedDocumentDropped(document: Document) {
                    val file = runWithReadAccess {
                        FileDocumentManager.getInstance().getFile(document)
                    } ?: return
                    runOnEdt { handleSavedSourceFile(file) }
                }
            },
        )
        project.messageBus.connect(this).subscribe(
            ModuleRootListener.TOPIC,
            object : ModuleRootListener {
                override fun rootsChanged(event: ModuleRootEvent) {
                    cachedContentRootPrefixes = null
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
                    val filteredEvents = filterAndCoalesceBulkVfsEvents(events)
                    if (filteredEvents.isEmpty()) {
                        return
                    }
                    for (event in filteredEvents) {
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

    /** Whether a non-viewer editor belonging to this project still displays [document]. */
    private fun isDocumentOpenInProject(
        document: Document,
        excludingEditor: Editor? = null,
    ): Boolean {
        return EditorFactory.getInstance().allEditors.any { editor ->
            editor !== excludingEditor &&
                editor.project == project &&
                !editor.isViewer &&
                !editor.isDisposed &&
                editor.document === document
        }
    }

    /**
     * Effective user-visible dirty state matching the IDE's modified-tab flag: after
     * Ctrl+Z Undo back to the saved content the platform's unsaved queue still holds
     * the document, but the modification stamp returns to the file's saved stamp.
     */
    private fun isDocumentDirtyNow(document: Document): Boolean {
        return runWithReadAccess {
            val fileDocumentManager = FileDocumentManager.getInstance()
            if (!fileDocumentManager.isDocumentUnsaved(document)) {
                false
            } else {
                val file = fileDocumentManager.getFile(document)
                file == null || !file.isValid || document.modificationStamp != file.modificationStamp
            }
        }
    }

    private fun isCommitActive(key: String): Boolean {
        return activeSaveCommits.containsKey(key)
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
        if (ApplicationManager.getApplication().isDispatchThread) {
            documentKeys[document] = key
        }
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
        documentKeys[document] = key
        if (!reconcileInFlight.add(key)) {
            reconcileRequested.add(key)
            return
        }
        val modificationStamp = runWithReadAccess { document.modificationStamp }
        val isUnsaved = isDocumentDirtyNow(document)
        val hasDraft = session.draftFor(key) != null
        val pendingSnapshot = session.pendingCommitFor(key)
        val sessionEpoch = session.epochFor(key)
        application.executeOnPooledThread {
            // Read full buffer text on a pooled thread inside a read action instead
            // of copying the whole document String on the EDT for every keystroke.
            val bufferText = try {
                runWithReadAccess { document.text }
            } catch (_: Exception) {
                null
            }
            if (bufferText == null || disposed.get() || project.isDisposed) {
                application.invokeLater { finishReconcile(key, document) }
                return@executeOnPooledThread
            }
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
            val sourceLines = splitSourceTextLines(sourceText)
            val initialState = resolveDocumentState(isUnsaved, bufferText, sourceText)
            val computedBufferLines = if (initialState == DocumentState.DIRTY && !hasDraft) {
                splitSourceTextLines(bufferText)
            } else {
                null
            }
            val computedChanges = if (computedBufferLines != null) {
                val baseLines = pendingSnapshot?.savedLines ?: sourceLines
                computeLineChanges(baseLines, computedBufferLines)
            } else {
                null
            }
            application.invokeLater {
                val openInProject = isDocumentOpenInProject(document)
                if (disposed.get() || project.isDisposed || !openInProject) {
                    finishReconcile(key, document)
                    return@invokeLater
                }
                val locationUnchanged = runWithReadAccess {
                    file.isValid &&
                        !file.isDirectory &&
                        resolver.resolve(file)?.let { fileKeyOf(it) == key } == true
                }
                val snapshotUnchanged = runWithReadAccess {
                    document.modificationStamp == modificationStamp &&
                        document.immutableCharSequence.contentEquals(bufferText)
                }
                if (
                    !locationUnchanged ||
                    session.epochFor(key) != sessionEpoch ||
                    !snapshotUnchanged
                ) {
                    finishReconcile(key, document, requestAgain = true)
                    return@invokeLater
                }

                val liveUnsaved = isDocumentDirtyNow(document)
                val liveState = resolveDocumentState(liveUnsaved, bufferText, sourceText)
                reconcileAppliedCount.incrementAndGet()
                if (liveState == DocumentState.CLEAN) {
                    session.setState(key, DocumentState.CLEAN)
                    if (
                        !isCommitActive(key) &&
                        document !in savingDocuments &&
                        session.draftFor(key) != null
                    ) {
                        session.discardDraft(key)
                    }
                    renderEditorsForDocument(document)
                    finishReconcile(key, document)
                    return@invokeLater
                }

                session.setState(key, DocumentState.DIRTY)
                if (session.draftFor(key) == null) {
                    val effectivePending = session.pendingCommitFor(key) ?: pendingSnapshot
                    val bufferLinesAfter = computedBufferLines ?: splitSourceTextLines(bufferText)
                    val changesToApply = if (
                        liveState == initialState &&
                        effectivePending === pendingSnapshot &&
                        computedChanges != null
                    ) {
                        computedChanges
                    } else {
                        val baseLines = effectivePending?.savedLines ?: sourceLines
                        computeLineChanges(baseLines, bufferLinesAfter)
                    }
                    session.applyInitialDraft(
                        key,
                        changesToApply,
                        bufferLinesAfter,
                        effectivePending,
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
        val wasRequested = reconcileRequested.remove(key)
        if (disposed.get() || project.isDisposed) {
            return
        }
        if (requestAgain || wasRequested) {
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
        if (disposed.get() || editor.project != project) {
            return
        }
        val document = editor.document
        if (isDocumentOpenInProject(document, excludingEditor = editor)) {
            return
        }
        ApplicationManager.getApplication().invokeLater {
            if (disposed.get() || project.isDisposed || isDocumentOpenInProject(document)) {
                return@invokeLater
            }
            val file = runWithReadAccess { FileDocumentManager.getInstance().getFile(document) }
            val resolvedByPath = file?.let { candidate ->
                runWithReadAccess { resolver.resolvePath(candidate.path) }
            }
            val key = documentKeys[document] ?: resolvedByPath?.let { fileKeyOf(it) }
            if (key == null) {
                pendingPreChanges.remove(document)
                return@invokeLater
            }
            val hasDraft = session.draftFor(key) != null
            if (isCommitActive(key)) {
                if (hasDraft) {
                    deferredCloseDocuments[key] = document
                } else {
                    clearClosedDocumentSession(key, document)
                }
            } else if (
                hasDraft &&
                file != null &&
                resolvedByPath != null &&
                document in savingDocuments
            ) {
                deferredCloseDocuments[key] = document
                val started = startSaveCommit(file, resolvedByPath, key)
                if (!started) {
                    deferredCloseDocuments.remove(key)
                    clearClosedDocumentSession(key, document)
                }
            } else {
                clearClosedDocumentSession(key, document)
            }
            pendingPreChanges.remove(document)
        }
    }

    private fun clearClosedDocumentSession(key: String, document: Document) {
        cancelSaveHandoff(document)
        session.clearDocument(key)
        reconcileRequested.remove(key)
        deferredCloseDocuments.remove(key)
        documentKeys.remove(document)
    }

    private fun renderEditorsForDocument(document: Document) {
        if (disposed.get() || project.isDisposed) {
            return
        }
        val application = ApplicationManager.getApplication()
        if (!application.isDispatchThread) {
            application.invokeLater { renderEditorsForDocument(document) }
            return
        }
        pendingRenderDocuments.add(document)
        scheduleRenderFlush()
    }

    private fun refreshAllEditors() {
        if (disposed.get() || project.isDisposed) {
            return
        }
        val application = ApplicationManager.getApplication()
        if (!application.isDispatchThread) {
            application.invokeLater { refreshAllEditors() }
            return
        }
        renderAllEditorsPending = true
        scheduleRenderFlush()
    }

    private fun scheduleRenderFlush() {
        if (renderFlushScheduled) {
            return
        }
        renderFlushScheduled = true
        ApplicationManager.getApplication().invokeLater { flushScheduledRenders() }
    }

    private fun flushScheduledRenders() {
        renderFlushScheduled = false
        val renderAll = renderAllEditorsPending
        val documentsToRender = if (renderAll) emptySet() else HashSet(pendingRenderDocuments)
        pendingRenderDocuments.clear()
        renderAllEditorsPending = false
        if (disposed.get() || project.isDisposed) {
            return
        }
        for (editor in EditorFactory.getInstance().allEditors) {
            if (editor.project != project || editor.isDisposed) {
                continue
            }
            if (renderAll || editor.document in documentsToRender) {
                renderEditor(editor)
            }
        }
    }

    private fun renderEditor(editor: Editor) {
        if (disposed.get() || editor.isDisposed) {
            return
        }
        renderExecutionCount.incrementAndGet()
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
        val documentIsUnsaved = isDocumentDirtyNow(document)
        val sourceMarks = if (documentIsUnsaved) {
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
            created.addAll(MarkDecorations.createHighlighters(editor, mark))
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

    /**
     * Cheap pre-filter and coalescing for VFS batches before posting per-path work
     * to the EDT. Drops non-rename property changes, paths outside all content
     * roots (unless under a `.human-review-marker` storage directory), and
     * repeated non-save content changes for the same file in one batch.
     */
    internal fun filterAndCoalesceBulkVfsEvents(events: List<VFileEvent>): List<VFileEvent> {
        val relevant = events.filter { event ->
            when (event) {
                is VFilePropertyChangeEvent -> event.isRename && (
                    isPotentiallyRelevantVfsPath(event.oldPath) ||
                        isPotentiallyRelevantVfsPath(event.newPath) ||
                        isPotentiallyRelevantVfsPath(event.path)
                    )
                is VFileMoveEvent ->
                    isPotentiallyRelevantVfsPath(event.oldPath) ||
                        isPotentiallyRelevantVfsPath(event.newPath)
                else -> isPotentiallyRelevantVfsPath(event.path)
            }
        }
        if (relevant.size < 2) {
            return relevant
        }
        val keepIndex = BooleanArray(relevant.size) { true }
        val seenContentPaths = HashSet<String>()
        var droppedCount = 0
        for (index in relevant.indices.reversed()) {
            val event = relevant[index]
            if (event is VFileContentChangeEvent && !event.isFromSave && !seenContentPaths.add(event.path)) {
                keepIndex[index] = false
                droppedCount += 1
            }
        }
        return if (droppedCount == 0) {
            relevant
        } else {
            relevant.filterIndexed { index, _ -> keepIndex[index] }
        }
    }

    private fun isPotentiallyRelevantVfsPath(rawPath: String): Boolean {
        val normalizedPath = if ('\\' in rawPath) {
            normalizeAbsolutePathForMatching(rawPath)
        } else {
            rawPath
        }
        if (hasStorageDirectorySegment(normalizedPath)) {
            return true
        }
        for (prefix in currentContentRootPrefixes()) {
            if (normalizedPath.length < prefix.length) {
                continue
            }
            val ignoreCase = prefix.startsWith("//") || (prefix.length >= 2 && prefix[1] == ':')
            if (normalizedPath.regionMatches(0, prefix, 0, prefix.length, ignoreCase)) {
                return true
            }
        }
        return false
    }

    private fun hasStorageDirectorySegment(normalizedPath: String): Boolean {
        val directorySegment = "/$MARKS_DIRECTORY"
        if (normalizedPath.startsWith("$MARKS_DIRECTORY/") || normalizedPath == MARKS_DIRECTORY) {
            return true
        }
        var searchFrom = 0
        while (true) {
            val index = normalizedPath.indexOf(directorySegment, searchFrom)
            if (index < 0) {
                return false
            }
            val endIndex = index + directorySegment.length
            if (endIndex == normalizedPath.length || normalizedPath[endIndex] == '/') {
                return true
            }
            searchFrom = index + 1
        }
    }

    private fun currentContentRootPrefixes(): List<String> {
        cachedContentRootPrefixes?.let { return it }
        val computed = runWithReadAccess {
            ProjectRootManager.getInstance(project).contentRoots
                .filter { it.isValid && it.isDirectory }
                .map { root -> normalizeAbsolutePathForMatching(root.path) }
                .map { normalized -> if (normalized.endsWith('/')) normalized else "$normalized/" }
        }
        cachedContentRootPrefixes = computed
        return computed
    }

    private fun dispatchVfsEvent(event: VFileEvent) {
        when (event) {
            is VFileContentChangeEvent -> {
                if (event.isFromSave) {
                    handleSavedSourceFile(event.file)
                } else {
                    scheduleSourcePruneForPath(event.path)
                }
            }
            is VFileCreateEvent -> scheduleSourcePruneForPath(event.path)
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
                        val removedCount = pruneStaleMarksForSource(
                            resolved.rootDirectory,
                            resolved.relativePath,
                        )
                        if (removedCount > 0) {
                            application.invokeLater {
                                if (!disposed.get() && !project.isDisposed) {
                                    refreshAllEditors()
                                }
                            }
                        }
                        return
                    }
                }
                if (isCommitActive(fileKeyOf(resolved))) {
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
            if (oldResolved != null && !isMarksStoragePath(oldResolved.relativePath)) {
                pendingDeleteTasks.remove(
                    absolutePathKey(oldResolved.rootDirectory, oldResolved.relativePath),
                )?.let { task -> alarm.cancelRequest(task) }
                scheduleSourceDeletionCleanup(oldResolved, requireMissing = false)
            }
            if (newResolved != null && !isMarksStoragePath(newResolved.relativePath)) {
                scheduleSourcePruneForPath(newPath)
            }
            return
        }
        if (oldResolved != null && newResolved == null) {
            abandonSessionsOutsideContentRoots(oldResolved)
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
        remapDocumentKeysForRename(oldBasePath(rename), newBasePath(rename))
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
    private fun oldBasePath(rename: PathRename): Path {
        return rename.oldRootDirectory.resolve(rename.oldRelativePath).toAbsolutePath().normalize()
    }

    private fun newBasePath(rename: PathRename): Path {
        return rename.newRootDirectory.resolve(rename.newRelativePath).toAbsolutePath().normalize()
    }

    private fun remapDocumentKeysForRename(oldBase: Path, newBase: Path) {
        val mappings = documentKeys.entries.mapNotNull { (document, key) ->
            val mapped = mapAbsoluteKeyUnderRename(key, oldBase, newBase) ?: return@mapNotNull null
            if (mapped == key) null else document to mapped
        }
        for ((document, mappedKey) in mappings) {
            documentKeys[document] = mappedKey
        }
    }

    private fun isKeyAtOrUnderBase(key: String, base: Path): Boolean {
        val keyPath = try {
            Path.of(key).toAbsolutePath().normalize()
        } catch (_: Exception) {
            return false
        }
        return keyPath.startsWith(base)
    }

    private fun abandonSessionsOutsideContentRoots(oldResolved: ResolvedWorkspaceFile) {
        val oldBase = oldResolved.rootDirectory.resolve(oldResolved.relativePath).toAbsolutePath().normalize()
        val candidateKeys = (
            session.trackedKeys() +
                activeSaveCommits.keys +
                documentKeys.values +
                deferredCloseDocuments.keys
            ).toSet()
        val affectedKeys = candidateKeys.filter { key ->
            isKeyAtOrUnderBase(key, oldBase)
        }.toSet()

        for (key in affectedKeys) {
            cancelPendingRetry(key)
            session.removePendingCommit(key)
            activeSaveCommits[key]?.cancelled = true
            session.clearDocument(key)
            reconcileRequested.remove(key)
            deferredCloseDocuments.remove(key)
        }
        documentKeys.entries.removeIf { (_, key) -> key in affectedKeys }

        val application = ApplicationManager.getApplication()
        application.executeOnPooledThread {
            if (disposed.get() || project.isDisposed) {
                return@executeOnPooledThread
            }
            try {
                store.deleteFileMarks(oldResolved.rootDirectory, oldResolved.relativePath)
            } catch (error: Exception) {
                log.warn(
                    "Failed to remove review marks for ${oldResolved.relativePath} after moving outside content roots: ${describeError(error)}",
                )
            }
            application.invokeLater {
                if (!disposed.get() && !project.isDisposed) {
                    refreshAllEditors()
                }
            }
        }
        refreshAllEditors()
    }

    private fun migrateActiveCommitState(
        rename: PathRename,
        newRootVirtualFile: VirtualFile,
        renameBarrier: CompletableFuture<Unit>,
    ) {
        val oldBase = oldBasePath(rename)
        val newBase = newBasePath(rename)
        val activeEntries = activeSaveCommits.entries.toList()
        for ((mapKey, commit) in activeEntries) {
            val mappedKey = mapAbsoluteKeyUnderRename(commit.key, oldBase, newBase) ?: continue
            val mappedRelativePath = mapRelativePathUnderRename(
                commit.resolved.relativePath,
                rename.oldRelativePath,
                rename.newRelativePath,
            ) ?: continue
            commit.key = mappedKey
            commit.resolved = ResolvedWorkspaceFile(
                rootDirectory = rename.newRootDirectory,
                rootVirtualFile = newRootVirtualFile,
                relativePath = mappedRelativePath,
            )
            commit.renameBarrier = renameBarrier
            if (activeSaveCommits.remove(mapKey, commit)) {
                activeSaveCommits[mappedKey] = commit
            }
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
        if (disposed.get() || project.isDisposed || isMarksStoragePath(relativePath)) {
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
        val sourcePath = rootDirectory.resolve(relativePath)
        val virtualFile = findVirtualFileForPath(sourcePath)
        // If the source changes again while this prune waits for the persistence
        // lock, abort the write and re-read before validating marks.
        for (attempt in 0 until PRUNE_SOURCE_RETRY_ATTEMPTS) {
            if (disposed.get() || project.isDisposed || hasPendingDraftState(key)) {
                return 0
            }
            if (store.getMarks(rootDirectory, relativePath).isEmpty()) {
                return 0
            }
            val sourceStampBefore = sourceFileStamp(sourcePath) ?: return 0
            val sourceText = loadSourceTextForPrune(sourcePath) ?: return 0
            val sourceStampAfter = sourceFileStamp(sourcePath) ?: return 0
            if (sourceStampBefore != sourceStampAfter) {
                continue
            }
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
            val sourceLines = splitSourceTextLines(sourceText)
            var removedCount = 0
            var sourceChangedWhileWaiting = false
            val status = try {
                store.updateFileMarks(rootDirectory, relativePath) { currentMarks ->
                    if (disposed.get() || project.isDisposed || hasPendingDraftState(key)) {
                        removedCount = 0
                        return@updateFileMarks currentMarks
                    }
                    if (!isPruneSourceStillCurrent(virtualFile, sourcePath, sourceStampAfter, documentSnapshot)) {
                        sourceChangedWhileWaiting = true
                        removedCount = 0
                        return@updateFileMarks currentMarks
                    }
                    val validMarks = validateMarksAgainstLines(currentMarks, sourceLines)
                    removedCount = currentMarks.size - validMarks.size
                    validMarks
                }
            } catch (error: Exception) {
                log.warn("Failed to prune review marks for $relativePath: ${describeError(error)}")
                return 0
            }
            if (sourceChangedWhileWaiting) {
                continue
            }
            if (status != MarksTransactionStatus.WRITTEN || removedCount <= 0) {
                return 0
            }
            log.info("[review] Removed $removedCount mark(s) from $relativePath because the source file changed.")
            return removedCount
        }
        return 0
    }

    /** Checks captured source and document versions without content IO or read locks. */
    private fun isPruneSourceStillCurrent(
        virtualFile: VirtualFile?,
        sourcePath: Path,
        expectedSourceStamp: SourceFileStamp,
        documentSnapshot: OpenDocumentSnapshot?,
    ): Boolean {
        if (sourceFileStamp(sourcePath) != expectedSourceStamp) {
            return false
        }
        if (virtualFile != null && documentSnapshot != null) {
            if (!virtualFile.isValid) {
                return false
            }
            val document = FileDocumentManager.getInstance().getCachedDocument(virtualFile) ?: return false
            if (
                document.modificationStamp != documentSnapshot.modificationStamp ||
                FileDocumentManager.getInstance().isDocumentUnsaved(document) != documentSnapshot.rawUnsaved
            ) {
                return false
            }
        }
        return true
    }

    private fun sourceFileStamp(sourcePath: Path): SourceFileStamp? {
        return try {
            val attributes = Files.readAttributes(sourcePath, BasicFileAttributes::class.java)
            if (attributes.isRegularFile) {
                SourceFileStamp(attributes.lastModifiedTime().toMillis(), attributes.size())
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun findVirtualFileForPath(path: Path): VirtualFile? {
        return try {
            runWithReadAccess { LocalFileSystem.getInstance().findFileByNioFile(path) }
        } catch (_: Exception) {
            null
        }
    }

    /** Reads source text from disk (same persisted source that [sourceFileStamp] describes). */
    private fun loadSourceTextForPrune(sourcePath: Path): String? {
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
                isDirty = isDocumentDirtyNow(document),
                rawUnsaved = fileDocumentManager.isDocumentUnsaved(document),
                modificationStamp = document.modificationStamp,
                bufferText = document.text,
            )
        }
    }

    private fun hasPendingDraftState(key: String): Boolean {
        return session.draftFor(key) != null ||
            isCommitActive(key) ||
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
    }

    private fun executeEditorCommand(editor: Editor, command: MarkCommand) {
        if (disposed.get() || project.isDisposed) {
            return
        }
        val context = captureEditorContext(editor, requireSelection = command.requiresSelection) ?: return
        val commandRange = when (command) {
            MarkCommand.ClearAll -> null
            else -> context.range ?: return
        }
        val key = fileKeyOf(context.resolved)
        if (isDirtyCommandPath(editor.document)) {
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
        val activeCommit = activeSaveCommits[key]
        val activeDraftToMerge: MarkDraft?
        if (activeCommit != null) {
            // Cancel the in-flight target so its later callback cannot overwrite this
            // command, and fold its draft into this command's transaction instead.
            activeCommit.cancelled = true
            activeSaveCommits.remove(key, activeCommit)
            activeDraftToMerge = activeCommit.draft
            session.bumpEpoch(key)
        } else {
            activeDraftToMerge = null
        }
        runWithReadAccess { FileDocumentManager.getInstance().getDocument(context.file) }
            ?.let { cancelSaveHandoff(it) }
        session.discardDraft(key)
        session.setState(key, DocumentState.CLEAN)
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
                MarkCommand.ClearSelection -> {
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
            activeDraftToMerge = activeDraftToMerge,
            transform = transform,
        )
    }

    private fun isDirtyCommandPath(document: Document): Boolean {
        return isDocumentDirtyNow(document)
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
            MarkCommand.ClearSelection -> {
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
                if (
                    !isDocumentOpenInProject(document) ||
                    runWithReadAccess { document.modificationStamp != modificationStamp || document.text != context.bufferText }
                ) {
                    scheduleReconcile(document)
                    return@invokeLater
                }
                val currentFile = runWithReadAccess { FileDocumentManager.getInstance().getFile(document) }
                val currentResolved = currentFile?.let { resolvedFile -> runWithReadAccess { resolver.resolve(resolvedFile) } }
                if (currentResolved == null || fileKeyOf(currentResolved) != key) {
                    return@invokeLater
                }
                val effectiveRange = when (command) {
                    MarkCommand.ClearAll -> null
                    else -> context.range ?: return@invokeLater
                }
                val liveUnsaved = isDocumentDirtyNow(document)
                val liveDocumentState = resolveDocumentState(liveUnsaved, context.bufferText, sourceText)
                val liveContext = context.copy(isDirty = liveUnsaved, resolved = currentResolved)
                if (liveDocumentState == DocumentState.CLEAN) {
                    session.setState(key, DocumentState.CLEAN)
                    runCleanCommand(key, command, effectiveRange, liveContext)
                    return@invokeLater
                }
                if (session.draftFor(key) == null) {
                    val effectivePending = session.pendingCommitFor(key) ?: pendingSnapshot
                    val changesToApply = if (effectivePending === pendingSnapshot) {
                        changes
                    } else {
                        val baseLines = effectivePending?.savedLines ?: splitSourceTextLines(sourceText)
                        computeLineChanges(baseLines, bufferLines)
                    }
                    session.applyInitialDraft(
                        key,
                        changesToApply,
                        bufferLines,
                        effectivePending,
                    ) {
                        store.getMarks(currentResolved.rootDirectory, currentResolved.relativePath)
                    }
                }
                session.setState(key, DocumentState.DIRTY)
                applyDraftCommand(key, document, command, liveContext, effectiveRange)
            }
        }
    }

    private fun runCleanStoreCommand(
        key: String,
        context: EditorCommandContext,
        pendingCommit: PendingMarkCommit?,
        mergePendingDraft: Boolean,
        activeDraftToMerge: MarkDraft? = null,
        transform: (List<Mark>, List<String>) -> List<Mark>,
    ) {
        val application = ApplicationManager.getApplication()
        val draftsToMerge = listOfNotNull(
            if (mergePendingDraft) pendingCommit?.draft else null,
            activeDraftToMerge,
        )
        application.executeOnPooledThread {
            val maxAttempts = CLEAN_COMMAND_RETRY_DELAYS_MILLISECONDS.size + 1
            try {
                var persisted = false
                for (attempt in 0 until maxAttempts) {
                    if (disposed.get() || project.isDisposed) {
                        return@executeOnPooledThread
                    }
                    if (attempt > 0) {
                        try {
                            Thread.sleep(CLEAN_COMMAND_RETRY_DELAYS_MILLISECONDS[attempt - 1])
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return@executeOnPooledThread
                        }
                        if (disposed.get() || project.isDisposed) {
                            return@executeOnPooledThread
                        }
                    }
                    val isClean = application.runReadAction(
                        Computable { isDocumentCleanOnDisk(context) },
                    )
                    if (!isClean) {
                        if (attempt == 0) {
                            return@executeOnPooledThread
                        }
                        log.warn(
                            "Stopped retrying review marks command for ${context.resolved.relativePath} because the document is no longer clean.",
                        )
                        return@executeOnPooledThread
                    }
                    val status = store.updateFileMarks(
                        context.resolved.rootDirectory,
                        context.resolved.relativePath,
                    ) { currentMarks ->
                        if (disposed.get() || project.isDisposed) {
                            return@updateFileMarks currentMarks
                        }
                        val baseMarks = draftsToMerge.fold(currentMarks) { acc, draft ->
                            mergeMarksOnSave(acc, draft, context.lines)
                        }
                        transform(baseMarks, context.lines)
                    }
                    if (status != MarksTransactionStatus.FAILED) {
                        persisted = true
                        break
                    }
                    log.warn(
                        "Failed to persist review marks for ${context.resolved.relativePath} (attempt ${attempt + 1}/$maxAttempts).",
                    )
                }
                if (!persisted) {
                    log.warn(
                        "Giving up persisting review marks for ${context.resolved.relativePath} after $maxAttempts attempts.",
                    )
                }
                if (disposed.get() || project.isDisposed) {
                    return@executeOnPooledThread
                }
                application.invokeLater {
                    if (disposed.get() || project.isDisposed) {
                        return@invokeLater
                    }
                    if (persisted && pendingCommit != null) {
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
            isDirty = isDocumentDirtyNow(document),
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
        val currentDirty = isDocumentDirtyNow(document)
        if (currentDirty != context.isDirty) {
            return false
        }
        if (
            document.modificationStamp != context.modificationStamp ||
            document.text != context.bufferText
        ) {
            return false
        }
        val currentResolved = if (context.file.isValid && !context.file.isDirectory) {
            resolver.resolve(context.file)
        } else {
            null
        }
        if (
            currentResolved == null ||
            currentResolved.rootDirectory != context.resolved.rootDirectory ||
            currentResolved.relativePath != context.resolved.relativePath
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

    private fun beginSaveHandoff(document: Document) {
        if (disposed.get() || project.isDisposed || !ApplicationManager.getApplication().isDispatchThread) {
            return
        }
        savingDocuments.add(document)
        savingTimeoutTasks.remove(document)?.let { previous -> alarm.cancelRequest(previous) }
        val file = runWithReadAccess { FileDocumentManager.getInstance().getFile(document) }
        val resolved = file?.let { candidate -> runWithReadAccess { resolver.resolve(candidate) } }
        if (resolved != null) {
            documentKeys[document] = fileKeyOf(resolved)
        }
        val task = object : Runnable {
            override fun run() {
                ApplicationManager.getApplication().invokeLater {
                    savingTimeoutTasks.remove(document, this)
                    if (disposed.get() || project.isDisposed || document !in savingDocuments) {
                        return@invokeLater
                    }
                    savingDocuments.remove(document)
                    val boundKey = documentKeys[document]
                    if (boundKey == null || !isCommitActive(boundKey)) {
                        settleTimedOutSaveHandoff(document)
                    } else {
                        renderEditorsForDocument(document)
                    }
                }
            }
        }
        savingTimeoutTasks[document] = task
        alarm.addRequest(task, SAVE_HANDOFF_TIMEOUT_MILLISECONDS)
    }

    private fun settleTimedOutSaveHandoff(document: Document) {
        val file = runWithReadAccess { FileDocumentManager.getInstance().getFile(document) }
        val resolved = file?.let { candidate -> runWithReadAccess { resolver.resolve(candidate) } }
        if (file != null && resolved != null) {
            val key = fileKeyOf(resolved)
            documentKeys[document] = key
            if (
                session.draftFor(key) != null &&
                !isDocumentDirtyNow(document) &&
                startSaveCommit(file, resolved, key)
            ) {
                return
            }
        }
        renderEditorsForDocument(document)
        scheduleReconcile(document)
    }

    private fun cancelSaveHandoff(document: Document) {
        savingDocuments.remove(document)
        savingTimeoutTasks.remove(document)?.let { task -> alarm.cancelRequest(task) }
    }

    private fun handleSavedSourceFile(file: VirtualFile) {
        val application = ApplicationManager.getApplication()
        if (!application.isDispatchThread) {
            application.invokeLater { handleSavedSourceFile(file) }
            return
        }
        if (disposed.get() || project.isDisposed || !file.isValid || file.isDirectory) {
            return
        }
        val resolved = runWithReadAccess { resolver.resolve(file) } ?: return
        val key = fileKeyOf(resolved)
        val document = runWithReadAccess { FileDocumentManager.getInstance().getDocument(file) }
        if (document != null) {
            documentKeys[document] = key
            cancelSaveHandoff(document)
        }
        session.bumpSaveRequest(key)
        if (isCommitActive(key)) {
            // Save2 arrived while Save1's commit is still running. The bumped save-request
            // counter makes the active commit chain a fresh commit at precheck or settle.
            if (document != null) {
                renderEditorsForDocument(document)
            }
            return
        }
        session.bumpEpoch(key)
        if (session.draftFor(key) == null) {
            session.setState(
                key,
                if (document != null && isDocumentDirtyNow(document)) {
                    DocumentState.DIRTY
                } else {
                    DocumentState.CLEAN
                },
            )
            if (document != null) {
                renderEditorsForDocument(document)
                scheduleReconcile(document)
            }
            return
        }
        startSaveCommit(file, resolved, key)
    }

    private fun startSaveCommit(
        file: VirtualFile,
        resolved: ResolvedWorkspaceFile,
        key: String,
    ): Boolean {
        val application = ApplicationManager.getApplication()
        if (!application.isDispatchThread || disposed.get() || project.isDisposed) {
            return false
        }
        if (activeSaveCommits.containsKey(key)) {
            return false
        }
        val document = runWithReadAccess { FileDocumentManager.getInstance().getDocument(file) } ?: return false
        val draft = session.draftFor(key) ?: return false
        val capturedRevision = session.revisionFor(key)
        val capturedEpoch = session.epochFor(key)
        cancelSaveHandoff(document)
        documentKeys[document] = key
        val target = ActiveSaveCommit(
            key = key,
            resolved = resolved,
            document = document,
            draft = draft,
            capturedRevision = capturedRevision,
            capturedEpoch = capturedEpoch,
            capturedSaveRequest = session.saveRequestFor(key),
        )
        activeSaveCommits[key] = target
        renderEditorsForDocument(document)
        application.executeOnPooledThread {
            val sourceText = readSavedSourceText(file, target.resolved)
            application.invokeLater {
                if (sourceText == null) {
                    endActiveSaveCommit(target)
                    if (!disposed.get() && !project.isDisposed) {
                        settleCommitSourceUnavailable(target)
                    }
                    return@invokeLater
                }
                if (disposed.get() || project.isDisposed || target.cancelled) {
                    endActiveSaveCommit(target)
                    finishDeferredCloseCleanup(target.key)
                    return@invokeLater
                }
                val currentKey = target.key
                if (session.epochFor(currentKey) != target.capturedEpoch) {
                    endActiveSaveCommit(target)
                    if (isDocumentOpenInProject(document)) {
                        scheduleReconcile(document)
                    }
                    finishDeferredCloseCleanup(currentKey)
                    return@invokeLater
                }
                if (isDocumentDirtyNow(document)) {
                    // Typing resumed after this save and no newer clean save completed:
                    // keep the live draft in memory for the next save.
                    endActiveSaveCommit(target)
                    session.setState(currentKey, DocumentState.DIRTY)
                    renderEditorsForDocument(document)
                    if (isDocumentOpenInProject(document)) {
                        scheduleReconcile(document)
                    }
                    finishDeferredCloseCleanup(currentKey)
                    return@invokeLater
                }
                val currentText = runWithReadAccess { document.text }
                val newerSaveRequested = session.saveRequestFor(currentKey) != target.capturedSaveRequest
                val capturedSourceStillCurrent =
                    resolveDocumentState(false, currentText, sourceText) == DocumentState.CLEAN
                if (newerSaveRequested || !capturedSourceStillCurrent) {
                    // The document is clean on disk, but sourceText was captured before a later
                    // save or external write. Chain a fresh commit against current disk content.
                    endActiveSaveCommit(target)
                    val currentFile = runWithReadAccess { FileDocumentManager.getInstance().getFile(document) }
                    val currentResolved = currentFile?.let { candidate ->
                        runWithReadAccess { resolver.resolve(candidate) }
                    }
                    val restarted = session.draftFor(currentKey) != null &&
                        currentFile != null &&
                        currentResolved != null &&
                        fileKeyOf(currentResolved) == currentKey &&
                        startSaveCommit(currentFile, currentResolved, currentKey)
                    if (!restarted) {
                        session.setState(currentKey, DocumentState.CLEAN)
                        refreshAllEditors()
                        if (isDocumentOpenInProject(document)) {
                            scheduleReconcile(document)
                        }
                    }
                    finishDeferredCloseCleanup(currentKey)
                    return@invokeLater
                }
                startCommitTransaction(target, sourceText)
            }
        }
        return true
    }

    internal open fun readSavedSourceText(file: VirtualFile, resolved: ResolvedWorkspaceFile): String? {
        val sourceFile = runWithReadAccess {
            if (file.isValid && !file.isDirectory) {
                file
            } else {
                LocalFileSystem.getInstance()
                    .findFileByNioFile(resolved.rootDirectory.resolve(resolved.relativePath))
            }
        }
        if (sourceFile == null || !sourceFile.isValid || sourceFile.isDirectory) {
            return null
        }
        return try {
            runWithReadAccess { VfsUtilCore.loadText(sourceFile) }
        } catch (error: Exception) {
            log.warn(
                "Failed to read saved source file ${resolved.relativePath}: ${describeError(error)}",
            )
            null
        }
    }

    private fun endActiveSaveCommit(target: ActiveSaveCommit) {
        activeSaveCommits.remove(target.key, target)
    }

    private fun startCommitTransaction(
        target: ActiveSaveCommit,
        sourceText: String,
    ) {
        val application = ApplicationManager.getApplication()
        application.executeOnPooledThread {
            val savedLines = splitSourceTextLines(sourceText)
            var finalStatus = MarksTransactionStatus.FAILED
            var attemptAborted = true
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
                    attemptAborted = true
                    break
                }
                val attemptKey = target.key
                val attemptResolved = target.resolved
                var attemptTargetChanged = false
                var attemptAbortedInTransaction = false
                val attemptStatus = try {
                    store.ensureRootLoaded(attemptResolved.rootDirectory)
                    store.updateFileMarks(attemptResolved.rootDirectory, attemptResolved.relativePath) { currentMarks ->
                        if (disposed.get() || project.isDisposed || target.cancelled) {
                            attemptAbortedInTransaction = true
                            return@updateFileMarks currentMarks
                        }
                        if (target.key != attemptKey || target.resolved != attemptResolved) {
                            attemptTargetChanged = true
                            return@updateFileMarks currentMarks
                        }
                        if (
                            session.epochFor(attemptKey) != target.capturedEpoch ||
                            session.revisionFor(attemptKey) != target.capturedRevision ||
                            session.saveRequestFor(attemptKey) != target.capturedSaveRequest
                        ) {
                            attemptAbortedInTransaction = true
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
                    attemptAborted = true
                    continue
                }
                finalStatus = attemptStatus
                attemptAborted = attemptAbortedInTransaction
                break
            }
            val currentFile = runWithReadAccess { FileDocumentManager.getInstance().getFile(target.document) }
            val latestSourceText = if (currentFile != null) {
                readSavedSourceText(currentFile, target.resolved) ?: sourceText
            } else {
                sourceText
            }
            application.invokeLater {
                endActiveSaveCommit(target)
                if (disposed.get() || project.isDisposed) {
                    return@invokeLater
                }
                settleSaveCommit(target, finalStatus, attemptAborted, latestSourceText)
            }
        }
    }

    private fun settleSaveCommit(
        target: ActiveSaveCommit,
        status: MarksTransactionStatus,
        attemptAborted: Boolean,
        latestSourceText: String,
    ) {
        val key = target.key
        val resolved = target.resolved
        val document = target.document
        if (target.cancelled || session.epochFor(key) != target.capturedEpoch) {
            finishDeferredCloseCleanup(key)
            return
        }

        val merged = !attemptAborted &&
            (status == MarksTransactionStatus.WRITTEN || status == MarksTransactionStatus.UNCHANGED)
        if (merged) {
            removePendingCommit(key)
        }

        if (isDocumentDirtyNow(document)) {
            // Edits after this save left the document dirty. Keep the live draft
            // in memory for the next save rather than writing or discarding it.
            session.setState(key, DocumentState.DIRTY)
            refreshAllEditors()
            if (isDocumentOpenInProject(document)) {
                scheduleReconcile(document)
            }
            finishDeferredCloseCleanup(key)
            return
        }

        val newerSaveRequested = session.saveRequestFor(key) != target.capturedSaveRequest
        session.setState(key, DocumentState.CLEAN)
        val currentDraft = session.draftFor(key)
        val capturedDraftStillCurrent = !attemptAborted &&
            !newerSaveRequested &&
            session.revisionFor(key) == target.capturedRevision &&
            currentDraft === target.draft

        if (capturedDraftStillCurrent) {
            if (merged) {
                session.discardDraft(key)
                session.bumpEpoch(key)
                session.setState(key, DocumentState.CLEAN)
                refreshAllEditors()
                finishDeferredCloseCleanup(key)
            } else {
                enqueueFailedSaveCommit(target.draft, key, resolved, latestSourceText)
            }
            return
        }

        if (currentDraft != null) {
            // A second save or another session-local update produced a newer draft
            // while this document is already clean on disk: commit that draft now.
            val currentFile = runWithReadAccess { FileDocumentManager.getInstance().getFile(document) }
            val currentResolved = currentFile?.let { candidate ->
                runWithReadAccess { resolver.resolve(candidate) }
            }
            val started = currentFile != null &&
                currentResolved != null &&
                fileKeyOf(currentResolved) == key &&
                startSaveCommit(currentFile, currentResolved, key)
            if (started) {
                return
            }
            enqueueFailedSaveCommit(currentDraft, key, resolved, latestSourceText)
            return
        }

        refreshAllEditors()
        finishDeferredCloseCleanup(key)
    }

    private fun enqueueFailedSaveCommit(
        draft: MarkDraft,
        key: String,
        resolved: ResolvedWorkspaceFile,
        latestSourceText: String,
    ) {
        log.warn(
            "Failed to commit review marks for ${resolved.relativePath}; scheduling retry.",
        )
        val savedLines = splitSourceTextLines(latestSourceText)
        cancelPendingRetry(key)
        val entry = session.enqueuePendingCommit(
            key,
            resolved.rootDirectory,
            resolved.relativePath,
            draft,
            savedLines,
        )
        session.discardDraft(key)
        session.bumpEpoch(key)
        session.setState(key, DocumentState.CLEAN)
        schedulePendingCommitRetry(entry, COMMIT_RETRY_DELAYS_MILLISECONDS.first())
        refreshAllEditors()
        finishDeferredCloseCleanup(key)
    }

    private fun finishDeferredCloseCleanup(key: String) {
        val document = deferredCloseDocuments.remove(key) ?: return
        if (disposed.get() || project.isDisposed) {
            return
        }
        if (isDocumentOpenInProject(document)) {
            return
        }
        clearClosedDocumentSession(key, document)
    }

    private fun settleCommitSourceUnavailable(target: ActiveSaveCommit) {
        val key = target.key
        if (!target.cancelled && session.epochFor(key) == target.capturedEpoch) {
            val document = target.document
            if (!isDocumentDirtyNow(document) && session.draftFor(key) != null) {
                val file = runWithReadAccess { FileDocumentManager.getInstance().getFile(document) }
                val currentResolved = file?.let { candidate -> runWithReadAccess { resolver.resolve(candidate) } }
                if (
                    file != null &&
                    currentResolved != null &&
                    fileKeyOf(currentResolved) == key &&
                    startSaveCommit(file, currentResolved, key)
                ) {
                    return
                }
            }
            val dirty = isDocumentDirtyNow(document)
            session.setState(key, if (dirty) DocumentState.DIRTY else DocumentState.CLEAN)
            if (dirty) {
                refreshAllEditors()
                if (isDocumentOpenInProject(document)) {
                    scheduleReconcile(document)
                }
            } else {
                // Clean document retaining a draft that could not be started: let reconcile settle it.
                if (isDocumentOpenInProject(document)) {
                    scheduleReconcile(document)
                }
                refreshAllEditors()
            }
        }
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
            schedulePendingCommitRetry(entry, 0L)
        }
    }

    private fun runPendingCommitRetry(entry: PendingMarkCommit) {
        if (disposed.get() || project.isDisposed) {
            return
        }
        if (!session.beginPendingRetry(entry.key, entry)) {
            return
        }
        val application = ApplicationManager.getApplication()
        application.executeOnPooledThread {
            if (disposed.get() || project.isDisposed) {
                session.releasePendingRetry(entry)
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
                        session.releasePendingRetry(entry)
                        return@invokeLater
                    }
                    if (sourceMissing) {
                        cancelPendingRetry(entry.key)
                        session.removePendingCommit(entry.key)
                        session.releasePendingRetry(entry)
                        refreshAllEditors()
                    } else if (sourceReadFailed) {
                        scheduleRetryAfterFailure(entry)
                    } else {
                        session.releasePendingRetry(entry)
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
                    session.releasePendingRetry(entry)
                    return@invokeLater
                }
                if (status == MarksTransactionStatus.WRITTEN || status == MarksTransactionStatus.UNCHANGED) {
                    cancelPendingRetry(entry.key)
                    session.finishPendingRetrySuccess(entry.key, entry)
                    refreshAllEditors()
                } else {
                    scheduleRetryAfterFailure(entry)
                }
            }
        }
    }

    private fun scheduleRetryAfterFailure(entry: PendingMarkCommit) {
        val retryCount = session.finishPendingRetryFailure(entry.key, entry) ?: return
        val nextDelay = COMMIT_RETRY_DELAYS_MILLISECONDS.getOrNull(retryCount)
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

    private data class SourceFileStamp(
        val lastModifiedMillis: Long,
        val size: Long,
    )

    private data class OpenDocumentSnapshot(
        val isDirty: Boolean,
        val rawUnsaved: Boolean,
        val modificationStamp: Long,
        val bufferText: String,
    )

    private class ActiveSaveCommit(
        @Volatile var key: String,
        @Volatile var resolved: ResolvedWorkspaceFile,
        val document: Document,
        val draft: MarkDraft,
        val capturedRevision: Long,
        val capturedEpoch: Long,
        val capturedSaveRequest: Long,
    ) {
        @Volatile
        var cancelled: Boolean = false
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

    internal fun draftForKeyForTest(key: String): MarkDraft? = session.draftFor(key)

    internal fun stateForKeyForTest(key: String): DocumentState? = session.stateFor(key)

    internal fun isReconcileIdleForTest(): Boolean = reconcileInFlight.isEmpty()

    internal fun renderExecutionCountForTest(): Long = renderExecutionCount.get()

    internal fun dispatchVfsEventForTest(event: VFileEvent) {
        dispatchVfsEvent(event)
    }

    internal fun sessionDraftCountForTest(): Int {
        return session.trackedKeys().count { session.draftFor(it) != null }
    }

    companion object {
        private val COMMIT_RETRY_DELAYS_MILLISECONDS = longArrayOf(2_000L, 5_000L, 15_000L)
        private val CLEAN_COMMAND_RETRY_DELAYS_MILLISECONDS = longArrayOf(150L, 600L, 2_000L)
        private const val DELETED_SOURCE_SETTLE_MILLISECONDS = 150L
        private const val SAVE_HANDOFF_TIMEOUT_MILLISECONDS = 5_000L
        private const val PRUNE_SOURCE_RETRY_ATTEMPTS = 2

        private fun createDefaultStore(): WorkspaceMarksStore {
            val log = Logger.getInstance(ReviewMarkerController::class.java)
            return WorkspaceMarksStore(
                storageAdapter = IntelliJMarkStorageAdapter(),
                logMessage = { message -> log.warn(message) },
            )
        }

        fun getInstance(project: Project): ReviewMarkerController = project.service()
    }
}
