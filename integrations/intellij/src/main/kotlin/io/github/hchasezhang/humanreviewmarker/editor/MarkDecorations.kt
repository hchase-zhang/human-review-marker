package io.github.hchasezhang.humanreviewmarker.editor

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.util.IconLoader
import com.intellij.ui.JBColor
import io.github.hchasezhang.humanreviewmarker.core.Mark
import io.github.hchasezhang.humanreviewmarker.core.MarkState
import java.awt.Color
import javax.swing.Icon

/** Renders review marks as full-line background colors with a gutter icon. */
object MarkDecorations {
    private val REVIEWED_BACKGROUND = JBColor(Color(0xD8, 0xF3, 0xDC), Color(0x22, 0x3B, 0x2A))
    private val QUESTION_BACKGROUND = JBColor(Color(0xFF, 0xF1, 0xC2), Color(0x3D, 0x34, 0x1C))
    private val REVIEWED_ATTRIBUTES = TextAttributes().apply { backgroundColor = REVIEWED_BACKGROUND }
    private val QUESTION_ATTRIBUTES = TextAttributes().apply { backgroundColor = QUESTION_BACKGROUND }
    private val REVIEWED_ICON: Icon = IconLoader.getIcon("/icons/check.svg", MarkDecorations::class.java)
    private val QUESTION_ICON: Icon = IconLoader.getIcon("/icons/question.svg", MarkDecorations::class.java)

    fun createHighlighter(editor: Editor, mark: Mark, onClearBlock: () -> Unit): RangeHighlighter? {
        val document = editor.document
        if (document.lineCount == 0) {
            return null
        }
        val startLine = mark.startLine.coerceIn(0, document.lineCount - 1)
        val endLine = mark.endLine.coerceIn(startLine, document.lineCount - 1)
        val startOffset = document.getLineStartOffset(startLine)
        val endOffset = document.getLineEndOffset(endLine).coerceAtLeast(startOffset)
        val attributes = if (mark.state == MarkState.REVIEWED) REVIEWED_ATTRIBUTES else QUESTION_ATTRIBUTES
        val highlighter = editor.markupModel.addRangeHighlighter(
            startOffset,
            endOffset,
            HighlighterLayer.ADDITIONAL_SYNTAX,
            attributes,
            HighlighterTargetArea.LINES_IN_RANGE,
        )
        highlighter.gutterIconRenderer = MarkGutterIconRenderer(mark, onClearBlock)
        return highlighter
    }

    private class MarkGutterIconRenderer(
        private val mark: Mark,
        private val onClearBlock: () -> Unit,
    ) : GutterIconRenderer() {
        private val clickAction = object : AnAction() {
            override fun actionPerformed(event: AnActionEvent) {
                onClearBlock()
            }

            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
        }

        override fun getIcon(): Icon {
            return if (mark.state == MarkState.REVIEWED) REVIEWED_ICON else QUESTION_ICON
        }

        override fun getTooltipText(): String {
            return if (mark.state == MarkState.REVIEWED) {
                "Reviewed - click to clear this mark"
            } else {
                "Question - click to clear this mark"
            }
        }

        override fun getClickAction(): AnAction = clickAction

        override fun equals(other: Any?): Boolean {
            return other is MarkGutterIconRenderer && other.mark == mark
        }

        override fun hashCode(): Int = mark.hashCode()
    }
}
