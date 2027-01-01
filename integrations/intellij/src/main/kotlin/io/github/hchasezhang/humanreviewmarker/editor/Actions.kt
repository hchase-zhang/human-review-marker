package io.github.hchasezhang.humanreviewmarker.editor

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Editor
import io.github.hchasezhang.humanreviewmarker.core.MarkState

abstract class SelectionMarkAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(event: AnActionEvent) {
        val editor = event.getData(CommonDataKeys.EDITOR)
        event.presentation.isEnabledAndVisible =
            editor != null && !editor.isViewer && editor.selectionModel.hasSelection()
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val editor = event.getData(CommonDataKeys.EDITOR) ?: return
        if (editor.isViewer) {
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

class ClearAllMarksInFileAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(event: AnActionEvent) {
        val editor = event.getData(CommonDataKeys.EDITOR)
        event.presentation.isEnabledAndVisible = editor != null && !editor.isViewer
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val editor = event.getData(CommonDataKeys.EDITOR) ?: return
        if (editor.isViewer) {
            return
        }
        ReviewMarkerController.getInstance(project).clearFileMarks(editor)
    }
}
