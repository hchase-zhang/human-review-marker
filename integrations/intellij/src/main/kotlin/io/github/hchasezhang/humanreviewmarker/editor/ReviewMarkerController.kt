package io.github.hchasezhang.humanreviewmarker.editor

import com.intellij.openapi.Disposable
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
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Computable
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import io.github.hchasezhang.humanreviewmarker.core.DocumentState
import io.github.hchasezhang.humanreviewmarker.core.LinePosition
import io.github.hchasezhang.humanreviewmarker.core.LineRange
import io.github.hchasezhang.humanreviewmarker.core.Mark
import io.github.hchasezhang.humanreviewmarker.core.MarkOperationContext
import io.github.hchasezhang.humanreviewmarker.core.MarkState
import io.github.hchasezhang.humanreviewmarker.core.Selection
import io.github.hchasezhang.humanreviewmarker.core.applyMarkState
import io.github.hchasezhang.humanreviewmarker.core.clearMarksInRange
import io.github.hchasezhang.humanreviewmarker.core.resolveDocumentState
import io.github.hchasezhang.humanreviewmarker.core.selectionToLineRange
import io.github.hchasezhang.humanreviewmarker.core.sha256Prefixed
import io.github.hchasezhang.humanreviewmarker.core.splitSourceTextLines
import io.github.hchasezhang.humanreviewmarker.storage.MarksTransactionStatus
import io.github.hchasezhang.humanreviewmarker.storage.WorkspaceMarksStore
import java.io.IOException
import java.nio.file.Path
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Project-level coordinator for review marks: resolves workspace files,
 * renders persisted marks on editors, and handles the mark and clear commands
 * for documents in the clean state.
 */
class ReviewMarkerController(private val project: Project) : Disposable {
    private val log = Logger.getInstance(ReviewMarkerController::class.java)
    private val store = WorkspaceMarksStore(
        storageAdapter = IntelliJMarkStorageAdapter(),
        logMessage = { message -> log.warn(message) },
    )
    private val resolver = IntelliJWorkspaceResolver(project)
    private val editorStates = ConcurrentHashMap<Editor, EditorRenderState>()
    private val requestedRootLoads = ConcurrentHashMap.newKeySet<Path>()
    private val disposed = AtomicBoolean(false)

    init {
        val editorFactory = EditorFactory.getInstance()
        editorFactory.eventMulticaster.addDocumentListener(
            object : DocumentListener {
                override fun documentChanged(event: DocumentEvent) {
                    renderEditorsForDocument(event.document)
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
        ApplicationManager.getApplication().invokeLater {
            if (disposed.get() || project.isDisposed) {
                return@invokeLater
            }
            refreshAllEditors()
        }
    }

    fun markSelection(editor: Editor, state: MarkState) {
        runOnEdt {
            val context = captureEditorContext(editor, requireSelection = true) ?: return@runOnEdt
            val range = context.range ?: return@runOnEdt
            runCleanTransaction(context) { currentMarks, lines ->
                applyMarkState(
                    currentMarks,
                    lines,
                    range.startLine,
                    range.endLine,
                    state,
                    MarkOperationContext(currentTimestamp(), { UUID.randomUUID().toString() }),
                )
            }
        }
    }

    fun clearSelection(editor: Editor) {
        runOnEdt {
            val context = captureEditorContext(editor, requireSelection = true) ?: return@runOnEdt
            val range = context.range ?: return@runOnEdt
            runCleanTransaction(context) { currentMarks, lines ->
                clearMarksInRange(currentMarks, lines, range.startLine, range.endLine) {
                    UUID.randomUUID().toString()
                }
            }
        }
    }

    fun clearFileMarks(editor: Editor) {
        runOnEdt {
            val context = captureEditorContext(editor, requireSelection = false) ?: return@runOnEdt
            runCleanTransaction(context) { _, _ -> emptyList() }
        }
    }

    fun clearMarkBlock(editor: Editor, mark: Mark) {
        runOnEdt {
            val context = captureEditorContext(editor, requireSelection = false) ?: return@runOnEdt
            runCleanTransaction(context) { currentMarks, lines ->
                clearMarksInRange(currentMarks, lines, mark.startLine, mark.endLine) {
                    UUID.randomUUID().toString()
                }
            }
        }
    }

    override fun dispose() {
        if (!disposed.compareAndSet(false, true)) {
            return
        }
        store.dispose()
        editorStates.clear()
    }

    private fun runOnEdt(action: () -> Unit) {
        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) {
            action()
        } else {
            application.invokeLater(action)
        }
    }

    private fun handleEditorCreated(editor: Editor) {
        if (editor.isViewer || editor.project != project) {
            return
        }
        renderEditor(editor)
    }

    private fun handleEditorReleased(editor: Editor) {
        editorStates.remove(editor)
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
        val persistedMarks = store.getMarks(resolved.rootDirectory, resolved.relativePath)
        val validMarks = validateMarksAgainstDocument(document, persistedMarks)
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
            val highlighter = MarkDecorations.createHighlighter(editor, mark) {
                clearMarkBlock(editor, mark)
            }
            if (highlighter != null) {
                created.add(highlighter)
            }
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

    /**
     * Validates persisted marks against the current document lines without
     * copying the whole document; only marked line ranges are hashed.
     */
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

    private fun captureEditorContext(editor: Editor, requireSelection: Boolean): EditorCommandContext? {
        if (editor.isViewer) {
            return null
        }
        val application = ApplicationManager.getApplication()
        return application.runReadAction(
            Computable { captureEditorContextInReadAction(editor, requireSelection) },
        )
    }

    private fun captureEditorContextInReadAction(editor: Editor, requireSelection: Boolean): EditorCommandContext? {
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
        )
    }

    private fun linePositionAt(document: Document, offset: Int): LinePosition {
        val line = document.getLineNumber(offset)
        return LinePosition(line, offset - document.getLineStartOffset(line))
    }

    private fun runCleanTransaction(
        context: EditorCommandContext,
        transform: (List<Mark>, List<String>) -> List<Mark>,
    ) {
        val application = ApplicationManager.getApplication()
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
                    transform(currentMarks, context.lines)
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
                    refreshAllEditors()
                }
            } catch (error: Exception) {
                log.warn("Failed to apply review marks command for ${context.resolved.relativePath}", error)
            }
        }
    }

    private fun isDocumentCleanOnDisk(context: EditorCommandContext): Boolean {
        val document = FileDocumentManager.getInstance().getDocument(context.file) ?: return false
        val currentDirty = FileDocumentManager.getInstance().isDocumentUnsaved(document)
        if (currentDirty != context.isDirty || document.text != context.bufferText) {
            return false
        }
        val sourceText = try {
            VfsUtilCore.loadText(context.file)
        } catch (_: IOException) {
            return false
        }
        return resolveDocumentState(currentDirty, context.bufferText, sourceText) == DocumentState.CLEAN
    }

    private fun currentTimestamp(): String {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS).toString()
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
    )

    companion object {
        fun getInstance(project: Project): ReviewMarkerController = project.service()
    }
}
