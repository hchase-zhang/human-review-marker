package io.github.hchasezhang.humanreviewmarker.editor

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import io.github.hchasezhang.humanreviewmarker.core.MARKS_DIRECTORY
import io.github.hchasezhang.humanreviewmarker.core.MarkState

/**
 * Returns whether [file] is a valid local non-directory file outside the
 * plugin's `.human-review-marker` storage directory. Content-root membership
 * is checked by the controller when a command executes.
 */
internal fun isMarkableSourceFile(file: VirtualFile?): Boolean {
    if (file == null || !file.isValid || file.isDirectory) {
        return false
    }
    if (file.fileSystem !is LocalFileSystem) {
        return false
    }
    return !file.path.contains("/$MARKS_DIRECTORY/")
}

private fun resolveActionFile(editor: Editor, event: AnActionEvent): VirtualFile? {
    return event.getData(CommonDataKeys.VIRTUAL_FILE)
        ?: FileDocumentManager.getInstance().getFile(editor.document)
}

abstract class SelectionMarkAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(event: AnActionEvent) {
        val editor = event.getData(CommonDataKeys.EDITOR)
        val file = editor?.let { resolveActionFile(it, event) }
        event.presentation.isEnabledAndVisible =
            editor != null &&
                !editor.isViewer &&
                !editor.isDisposed &&
                isMarkableSourceFile(file) &&
                editor.selectionModel.hasSelection()
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val editor = event.getData(CommonDataKeys.EDITOR) ?: return
        if (editor.isViewer || editor.isDisposed) {
            return
        }
        perform(ReviewMarkerController.getInstance(project), editor)
    }

    protected abstract fun perform(controller: ReviewMarkerController, editor: Editor)
}

class MarkAsReviewedAction : SelectionMarkAction() {
    override fun perform(controller: ReviewMarkerController, editor: Editor) {
        controller.markSelection(editor, MarkState.REVIEWED)
    }
}

class MarkAsQuestionAction : SelectionMarkAction() {
    override fun perform(controller: ReviewMarkerController, editor: Editor) {
        controller.markSelection(editor, MarkState.QUESTION)
    }
}

class ClearMarksInSelectionAction : SelectionMarkAction() {
    override fun perform(controller: ReviewMarkerController, editor: Editor) {
        controller.clearSelection(editor)
    }
}

class ClearAllMarksInFileAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(event: AnActionEvent) {
        val editor = event.getData(CommonDataKeys.EDITOR)
        val file = editor?.let { resolveActionFile(it, event) }
        event.presentation.isEnabledAndVisible =
            editor != null &&
                !editor.isViewer &&
                !editor.isDisposed &&
                isMarkableSourceFile(file)
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val editor = event.getData(CommonDataKeys.EDITOR) ?: return
        if (editor.isViewer || editor.isDisposed) {
            return
        }
        ReviewMarkerController.getInstance(project).clearFileMarks(editor)
    }
}
