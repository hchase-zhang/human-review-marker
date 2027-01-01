package io.github.hchasezhang.humanreviewmarker.editor

import io.github.hchasezhang.humanreviewmarker.core.LinePosition
import io.github.hchasezhang.humanreviewmarker.core.TextChange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TextChangeCoordinatesTest {
    @Test
    fun `single-line replacement keeps the start position and advances within the line`() {
        val change = textChangeFromFragments(LinePosition(0, 2), "ab", "xyz")

        assertEquals(TextChange(0, 2, 0, 4, "xyz"), change)
    }

    @Test
    fun `multi-line old fragment advances to the next lines`() {
        val change = textChangeFromFragments(LinePosition(1, 3), "x\ny\n", "z")

        assertEquals(TextChange(1, 3, 3, 0, "z"), change)
    }

    @Test
    fun `crlf and cr count as a single line break`() {
        assertEquals(
            TextChange(0, 1, 2, 0, ""),
            textChangeFromFragments(LinePosition(0, 1), "a\r\nb\r", ""),
        )
        assertEquals(
            TextChange(0, 1, 1, 1, ""),
            textChangeFromFragments(LinePosition(0, 1), "a\rb", ""),
        )
    }

    @Test
    fun `empty old fragment yields an insertion change at the start position`() {
        assertEquals(
            TextChange(4, 2, 4, 2, "inserted"),
            textChangeFromFragments(LinePosition(4, 2), "", "inserted"),
        )
    }
}
