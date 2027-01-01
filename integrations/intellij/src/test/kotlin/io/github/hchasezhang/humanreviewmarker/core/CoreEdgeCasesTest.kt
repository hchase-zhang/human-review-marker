package io.github.hchasezhang.humanreviewmarker.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class CoreEdgeCasesTest {

    @Test
    fun `serialize and parse round trip preserves non-ASCII ids and escapes control characters`() {
        val mark = Mark(
            id = "id-中文-\"引号\"-\\-\n-\t-\u0001-\b-\u000C-\r",
            startLine = 0,
            endLine = 0,
            state = MarkState.REVIEWED,
            textHash = "sha256:ca978112ca1bbdcafac231b39a23dc4da786eff8147c4e72b9807785afee48bb",
            markedAt = "2026-10-24T10:00:00Z",
        )
        val file = MarksFile(files = mapOf("src/中文/😀.ts" to FileMarks(listOf(mark))))

        val content = serializeMarksFile(file)

        assertTrue(content.contains("\"src/中文/😀.ts\""))
        assertTrue(content.contains("\\\"引号\\\"-\\\\-\\n-\\t-\\u0001-\\b-\\f-\\r"))
        assertEquals(file.files, parseMarksFile(content).files)
    }

    @Test
    fun `lone surrogates serialize as escapes and round trip through UTF-8 file writes`() {
        val mark = Mark(
            id = "a\uD800b\uD83D\uDE00",
            startLine = 0,
            endLine = 0,
            state = MarkState.REVIEWED,
            textHash = "sha256:ca978112ca1bbdcafac231b39a23dc4da786eff8147c4e72b9807785afee48bb",
            markedAt = "2026-10-24T10:00:00Z",
        )
        val file = MarksFile(files = mapOf("src/\uDC00.ts" to FileMarks(listOf(mark))))
        val content = serializeMarksFile(file)

        assertTrue(content.contains("\"a\\ud800b\uD83D\uDE00\""))
        assertTrue(content.contains("\"src/\\udc00.ts\""))

        val tempFile = Files.createTempFile("hrm-surrogate-", ".json")
        try {
            Files.writeString(tempFile, content, StandardCharsets.UTF_8)
            val written = Files.readString(tempFile, StandardCharsets.UTF_8)
            assertEquals(file.files, parseMarksFile(written).files)
        } finally {
            Files.deleteIfExists(tempFile)
        }
    }

    @Test
    fun `unpaired surrogates hash like U+FFFD instead of ASCII question mark`() {
        assertEquals(sha256Prefixed("\uFFFD"), sha256Prefixed("\uD800"))
        assertEquals(sha256Prefixed("\uFFFD"), sha256Prefixed("\uDC00"))
        assertEquals(sha256Prefixed("\uFFFD\uFFFD"), sha256Prefixed("\uD800\uD800"))
        assertEquals(sha256Prefixed("a\uFFFDb"), sha256Prefixed("a\uD800b"))
        assertTrue(sha256Prefixed("\uD800") != sha256Prefixed("?"))
        assertTrue(sha256Prefixed("\uD83D\uDE00") != sha256Prefixed("\uFFFD"))
    }

    @Test
    fun `parse accepts integral floating point numbers and rejects strings`() {
        val raw = """{"version":1.0,"files":{"a.ts":{"marks":[{"id":"m1","startLine":1.0,"endLine":1,"state":"reviewed","textHash":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","markedAt":"2026-10-24T10:00:00Z"}]}}}"""

        val parsed = parseMarksFile(raw)

        assertEquals(1, parsed.files["a.ts"]?.marks?.single()?.startLine)

        val stringVersion = """{"version":"1","files":{}}"""
        assertThrows(IllegalArgumentException::class.java) { parseMarksFile(stringVersion) }
    }

    @Test
    fun `parse rejects trailing garbage and non-numeric line values`() {
        assertThrows(IllegalArgumentException::class.java) { parseMarksFile("""{"version":1,"files":{}} extra""") }

        val raw = """{"version":1,"files":{"a.ts":{"marks":[{"id":"m1","startLine":"0","endLine":0,"state":"reviewed","textHash":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","markedAt":"2026-10-24T10:00:00Z"}]}}}"""
        val parsed = parseMarksFile(raw)
        assertTrue(parsed.files.isEmpty())
    }

    @Test
    fun `computeLineChanges falls back to one replacement hunk for huge middles`() {
        val beforeLines = (0 until 1001).map { "before-$it" }
        val afterLines = (0 until 1001).map { "after-$it" }

        val changes = computeLineChanges(beforeLines, afterLines)

        assertEquals(1, changes.size)
        assertEquals(TextChange(0, 0, 1001, 0, afterLines.joinToString("\n", postfix = "\n")), changes.single())
    }

    @Test
    fun `computeLineChanges keeps the bounded fallback when both middles overflow an Int product`() {
        val lineCount = 47_000
        val beforeLines = (0 until lineCount).map { "before-$it" }
        val afterLines = (0 until lineCount).map { "after-$it" }

        val changes = computeLineChanges(beforeLines, afterLines)

        assertEquals(1, changes.size)
        assertEquals(TextChange(0, 0, lineCount, 0, afterLines.joinToString("\n", postfix = "\n")), changes.single())
    }

    @Test
    fun `normalizeMarks trims overlapping later mark and recomputes only its hash`() {
        val lines = listOf("zero", "one", "two", "three", "four")
        val earlier = Mark(
            id = "earlier",
            startLine = 1,
            endLine = 2,
            state = MarkState.REVIEWED,
            textHash = hashMarkedLines(lines, 1, 2),
            markedAt = "2026-10-24T10:00:00Z",
        )
        val later = Mark(
            id = "later",
            startLine = 2,
            endLine = 4,
            state = MarkState.QUESTION,
            textHash = "sha256:stale",
            markedAt = "2026-10-24T10:01:00Z",
        )

        val normalized = normalizeMarks(listOf(later, earlier), lines)

        assertEquals(2, normalized.size)
        assertEquals(earlier, normalized[0])
        assertEquals("later", normalized[1].id)
        assertEquals(3, normalized[1].startLine)
        assertEquals(4, normalized[1].endLine)
        assertEquals("2026-10-24T10:01:00Z", normalized[1].markedAt)
        assertEquals(hashMarkedLines(lines, 3, 4), normalized[1].textHash)
    }

    @Test
    fun `normalizeMarks drops fully covered later mark and keeps adjacent blocks separate`() {
        val lines = listOf("zero", "one", "two", "three", "four")
        val first = Mark(
            id = "first",
            startLine = 0,
            endLine = 2,
            state = MarkState.REVIEWED,
            textHash = hashMarkedLines(lines, 0, 2),
            markedAt = "2026-10-24T10:00:00Z",
        )
        val covered = Mark(
            id = "covered",
            startLine = 1,
            endLine = 2,
            state = MarkState.QUESTION,
            textHash = hashMarkedLines(lines, 1, 2),
            markedAt = "2026-10-24T10:01:00Z",
        )
        val adjacent = Mark(
            id = "adjacent",
            startLine = 3,
            endLine = 4,
            state = MarkState.REVIEWED,
            textHash = hashMarkedLines(lines, 3, 4),
            markedAt = "2026-10-24T10:02:00Z",
        )

        val normalized = normalizeMarks(listOf(covered, adjacent, first), lines)

        assertEquals(listOf("first", "adjacent"), normalized.map { it.id })
    }

    @Test
    fun `selectionToLineRange normalizes a reversed selection and excludes a trailing column zero line`() {
        val reversed = Selection(LinePosition(3, 0), LinePosition(2, 5))
        assertEquals(LineRange(2, 2), selectionToLineRange(reversed))
    }

    @Test
    fun `selectionToLineRange returns null for an empty selection`() {
        assertNull(selectionToLineRange(Selection(LinePosition(2, 3), LinePosition(2, 3))))
    }

    @Test
    fun `applyMarkState returns valid marks unchanged for an out-of-document range and consumes no ids`() {
        val lines = listOf("zero", "one", "two")
        val existing = Mark(
            id = "m1",
            startLine = 0,
            endLine = 0,
            state = MarkState.REVIEWED,
            textHash = hashMarkedLines(lines, 0, 0),
            markedAt = "2026-10-24T10:00:00Z",
        )
        var createdIds = 0

        val result = applyMarkState(
            listOf(existing),
            lines,
            startLine = 5,
            endLine = 6,
            state = MarkState.QUESTION,
            context = MarkOperationContext("2026-10-24T11:00:00Z") {
                createdIds += 1
                "new-$createdIds"
            },
        )

        assertEquals(listOf(existing), result)
        assertEquals(0, createdIds)
    }

    @Test
    fun `clearMarksInRange keeps stale marks out and splits a spanning mark with fresh ids`() {
        val lines = listOf("zero", "one", "two", "three", "four", "five")
        val spanning = Mark(
            id = "span",
            startLine = 1,
            endLine = 4,
            state = MarkState.REVIEWED,
            textHash = hashMarkedLines(lines, 1, 4),
            markedAt = "2026-10-24T10:00:00Z",
        )
        val stale = Mark(
            id = "stale",
            startLine = 0,
            endLine = 0,
            state = MarkState.REVIEWED,
            textHash = "sha256:stale",
            markedAt = "2026-10-24T10:00:00Z",
        )
        val ids = ArrayDeque(listOf("left", "right"))

        val result = clearMarksInRange(listOf(stale, spanning), lines, 2, 3) { ids.removeFirst() }

        assertEquals(listOf("left", "right"), result.map { it.id })
        assertEquals(LineRange(1, 1), LineRange(result[0].startLine, result[0].endLine))
        assertEquals(LineRange(4, 4), LineRange(result[1].startLine, result[1].endLine))
        assertEquals(hashMarkedLines(lines, 1, 1), result[0].textHash)
        assertEquals(hashMarkedLines(lines, 4, 4), result[1].textHash)
        assertTrue(ids.isEmpty())
    }

    @Test
    fun `parseMarksFile keeps marks ordered and drops a later overlapping one`() {
        val raw = """{"version":1,"files":{"a.ts":{"marks":[{"id":"b","startLine":2,"endLine":3,"state":"reviewed","textHash":"sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","markedAt":"2026-10-24T10:00:00Z"},{"id":"a","startLine":2,"endLine":2,"state":"question","textHash":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","markedAt":"2026-10-24T10:00:00Z"}]}}}"""

        val parsed = parseMarksFile(raw)

        assertEquals(listOf("a"), parsed.files["a.ts"]?.marks?.map { it.id })
        assertNotNull(parsed.files["a.ts"])
    }
}
