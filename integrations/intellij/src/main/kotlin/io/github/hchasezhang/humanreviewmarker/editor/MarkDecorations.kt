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
import com.intellij.ui.JBColor
import io.github.hchasezhang.humanreviewmarker.core.Mark
import io.github.hchasezhang.humanreviewmarker.core.MarkState
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Path2D
import javax.swing.Icon

/** Renders review marks as full-line background colors with a gutter icon. */
object MarkDecorations {
    private val REVIEWED_BACKGROUND = JBColor(Color(0xD8, 0xF3, 0xDC), Color(0x22, 0x3B, 0x2A))
    private val QUESTION_BACKGROUND = JBColor(Color(0xFF, 0xF1, 0xC2), Color(0x3D, 0x34, 0x1C))
    private val REVIEWED_ATTRIBUTES = TextAttributes().apply { backgroundColor = REVIEWED_BACKGROUND }
    private val QUESTION_ATTRIBUTES = TextAttributes().apply { backgroundColor = QUESTION_BACKGROUND }
    private val REVIEWED_ICON = MarkGlyphIcon(MarkState.REVIEWED)
    private val QUESTION_ICON = MarkGlyphIcon(MarkState.QUESTION)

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

    private class MarkGlyphIcon(private val state: MarkState) : Icon {
        override fun getIconWidth(): Int = GLYPH_SIZE

        override fun getIconHeight(): Int = GLYPH_SIZE

        override fun paintIcon(component: Component?, graphics: Graphics, x: Int, y: Int) {
            val graphics2D = graphics.create() as Graphics2D
            try {
                graphics2D.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val size = GLYPH_SIZE.toFloat()
                graphics2D.color = if (state == MarkState.REVIEWED) REVIEWED_GLYPH_COLOR else QUESTION_GLYPH_COLOR
                graphics2D.fillOval(x, y, GLYPH_SIZE, GLYPH_SIZE)
                graphics2D.color = Color.WHITE
                if (state == MarkState.REVIEWED) {
                    graphics2D.stroke = BasicStroke(1.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                    val check = Path2D.Float()
                    check.moveTo(x + size * 0.26f, y + size * 0.52f)
                    check.lineTo(x + size * 0.43f, y + size * 0.69f)
                    check.lineTo(x + size * 0.74f, y + size * 0.34f)
                    graphics2D.draw(check)
                } else {
                    graphics2D.font = Font(Font.SANS_SERIF, Font.BOLD, (size * 0.68f).toInt())
                    val text = "?"
                    val metrics = graphics2D.fontMetrics
                    val textX = x + (GLYPH_SIZE - metrics.stringWidth(text)) / 2
                    val textY = y + (GLYPH_SIZE - metrics.height) / 2 + metrics.ascent
                    graphics2D.drawString(text, textX, textY)
                }
            } finally {
                graphics2D.dispose()
            }
        }
    }

    private const val GLYPH_SIZE = 14
    private val REVIEWED_GLYPH_COLOR = JBColor(Color(0x2E, 0xA0, 0x43), Color(0x4C, 0xC3, 0x6A))
    private val QUESTION_GLYPH_COLOR = JBColor(Color(0xD9, 0x9A, 0x00), Color(0xF0, 0xB4, 0x1A))
}
