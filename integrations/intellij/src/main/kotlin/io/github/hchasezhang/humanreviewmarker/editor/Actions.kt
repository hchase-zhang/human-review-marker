package io.github.hchasezhang.humanreviewmarker.editor

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import io.github.hchasezhang.humanreviewmarker.core.MarkState
import io.github.hchasezhang.humanreviewmarker.core.isMarksStoragePath

/**
 * Returns whether [file] is a local source file inside one of the project's content
 * roots and outside the root-level `.human-review-marker` storage directory.
 */
internal fun isMarkableSourceFile(file: VirtualFile?, project: Project?): Boolean {
    if (file == null || project == null || !file.isValid || file.isDirectory) {
        return false
    }
    if (file.fileSystem !is LocalFileSystem) {
        return false
    }
    val owningRoot = ProjectRootManager.getInstance(project).contentRoots
        .filter { root -> root.isValid && root.isDirectory && VfsUtilCore.isAncestor(root, file, false) }
        .minByOrNull { root -> root.path.length }
        ?: return false
    val relativePath = VfsUtilCore.getRelativePath(file, owningRoot, '/') ?: return false
    return !isMarksStoragePath(relativePath)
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
                isMarkableSourceFile(file, event.project) &&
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
                isMarkableSourceFile(file, event.project)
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
