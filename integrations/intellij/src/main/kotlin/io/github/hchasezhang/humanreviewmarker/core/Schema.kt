package io.github.hchasezhang.humanreviewmarker.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.floor

private val ALLOWED_ROOT_KEYS = setOf("version", "files")
private val ALLOWED_FILE_ENTRY_KEYS = setOf("marks")
private val ALLOWED_MARK_KEYS = setOf("id", "startLine", "endLine", "state", "textHash", "markedAt")
private val TEXT_HASH_PATTERN = Regex("^sha256:[0-9a-f]{64}$")
private val ISO_DATE_TIME_PATTERN = Regex(
    """^(\d{4})-(\d{2})-(\d{2})[Tt](\d{2}):(\d{2}):(\d{2})(?:\.\d+)?(?:[Zz]|([+-])(\d{2}):(\d{2}))$""",
)

fun createEmptyMarksFile(): MarksFile = MarksFile(version = MARKS_FILE_VERSION, files = emptyMap())

private fun hasOnlyKeys(record: JsonObject, allowed: Set<String>): Boolean {
    return record.keys.all { it in allowed }
}

private fun isLeapYear(year: Int): Boolean {
    return year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)
}

private fun daysInMonth(year: Int, month: Int): Int {
    if (month == 2) {
        return if (isLeapYear(year)) 29 else 28
    }
    return if (month == 4 || month == 6 || month == 9 || month == 11) 30 else 31
}

/** Validate an RFC 3339 date-time string as required by the JSON Schema. */
private fun isValidDateTime(value: String): Boolean {
    val match = ISO_DATE_TIME_PATTERN.matchEntire(value) ?: return false
    val groups = match.groupValues
    val year = groups[1].toInt()
    val month = groups[2].toInt()
    val day = groups[3].toInt()
    val hour = groups[4].toInt()
    val minute = groups[5].toInt()
    val second = groups[6].toInt()
    val offsetHour = match.groups[8]?.value?.toIntOrNull() ?: 0
    val offsetMinute = match.groups[9]?.value?.toIntOrNull() ?: 0
    if (month < 1 || month > 12 || day < 1 || day > daysInMonth(year, month)) {
        return false
    }
    if (hour > 23 || minute > 59 || second > 59) {
        return false
    }
    return offsetHour <= 23 && offsetMinute <= 59
}

private fun jsonStringField(record: JsonObject, key: String): String? {
    val element = record[key]
    if (element !is JsonPrimitive || !element.isString) {
        return null
    }
    return element.content
}

/**
 * Reads an integer field with JavaScript `Number.isInteger` semantics, limited
 * to the `Int` range used by the plugin's line model; values outside that range
 * are treated as malformed.
 */
private fun jsonIntegerField(record: JsonObject, key: String): Int? {
    val element = record[key]
    if (element !is JsonPrimitive || element.isString) {
        return null
    }
    val number = element.content.toDoubleOrNull() ?: return null
    if (!number.isFinite() || number != floor(number)) {
        return null
    }
    if (number < Int.MIN_VALUE || number > Int.MAX_VALUE) {
        return null
    }
    return number.toInt()
}

/**
 * Parse a marks file. Throws if the root is invalid, contains unsupported
 * properties at the root, or has an unsupported version; malformed individual
 * file entries or marks are dropped silently.
 */
fun parseMarksFile(raw: String): MarksFile {
    val parsed: JsonElement = try {
        requireStrictJsonSyntax(raw)
        Json.parseToJsonElement(raw)
    } catch (error: Exception) {
        throw IllegalArgumentException("Marks file is not valid JSON: ${error.message}", error)
    }

    if (parsed !is JsonObject) {
        throw IllegalArgumentException("Marks file root must be an object.")
    }
    if (!hasOnlyKeys(parsed, ALLOWED_ROOT_KEYS)) {
        throw IllegalArgumentException("Marks file contains unsupported properties.")
    }
    val version = jsonIntegerField(parsed, "version")
        ?: throw IllegalArgumentException("Unsupported marks file version: ${parsed["version"]}")
    if (version != MARKS_FILE_VERSION) {
        throw IllegalArgumentException("Unsupported marks file version: $version")
    }
    val rawFiles = parsed["files"] as? JsonObject
        ?: throw IllegalArgumentException("Marks file \"files\" must be an object.")

    val files = linkedMapOf<String, FileMarks>()
    for ((filePath, rawFile) in rawFiles) {
        if (rawFile !is JsonObject || !hasOnlyKeys(rawFile, ALLOWED_FILE_ENTRY_KEYS)) {
            continue
        }
        val rawMarks = rawFile["marks"] as? JsonArray ?: continue
        val marks = sanitizeMarks(rawMarks)
        if (marks.isNotEmpty()) {
            files[filePath] = FileMarks(marks)
        }
    }

    return MarksFile(version = MARKS_FILE_VERSION, files = files)
}

private fun sanitizeMarks(rawMarks: JsonArray): List<Mark> {
    val candidates = mutableListOf<Mark>()

    for (raw in rawMarks) {
        if (raw !is JsonObject || !hasOnlyKeys(raw, ALLOWED_MARK_KEYS)) {
            continue
        }
        val id = jsonStringField(raw, "id")
        if (id.isNullOrEmpty()) {
            continue
        }
        val startLine = jsonIntegerField(raw, "startLine")
        if (startLine == null || startLine < 0) {
            continue
        }
        val endLine = jsonIntegerField(raw, "endLine")
        if (endLine == null || endLine < startLine) {
            continue
        }
        val state = MarkState.fromValue(jsonStringField(raw, "state"))
            ?: continue
        val textHash = jsonStringField(raw, "textHash")
        if (textHash == null || !TEXT_HASH_PATTERN.matches(textHash)) {
            continue
        }
        val markedAt = jsonStringField(raw, "markedAt")
        if (markedAt == null || !isValidDateTime(markedAt)) {
            continue
        }
        candidates.add(
            Mark(
                id = id,
                startLine = startLine,
                endLine = endLine,
                state = state,
                textHash = textHash,
                markedAt = markedAt,
            ),
        )
    }

    candidates.sortWith(compareBy({ it.startLine }, { it.endLine }))

    val result = mutableListOf<Mark>()
    for (mark in candidates) {
        val last = result.lastOrNull()
        if (last != null && mark.startLine <= last.endLine) {
            continue
        }
        result.add(mark)
    }
    return result
}

/**
 * Serialize in the canonical form defined in `spec/README.md`: two-space
 * indentation, sorted file keys, omitted empty file entries, marks sorted by
 * range with canonical field order, defined string escaping, and a trailing
 * newline.
 */
fun serializeMarksFile(file: MarksFile): String {
    val nonEmptyFiles = file.files.entries
        .filter { (_, fileMarks) -> fileMarks.marks.isNotEmpty() }
        .sortedBy { (path, _) -> path }

    val builder = StringBuilder()
    builder.append("{\n")
    builder.append("  \"version\": ").append(MARKS_FILE_VERSION).append(",\n")
    if (nonEmptyFiles.isEmpty()) {
        builder.append("  \"files\": {}\n")
        builder.append("}\n")
        return builder.toString()
    }

    builder.append("  \"files\": {\n")
    nonEmptyFiles.forEachIndexed { fileIndex, (filePath, fileMarks) ->
        builder.append("    ")
        builder.append(encodeJsonString(filePath))
        builder.append(": {\n")
        builder.append("      \"marks\": [\n")
        val sortedMarks = fileMarks.marks.sortedWith(compareBy({ it.startLine }, { it.endLine }))
        sortedMarks.forEachIndexed { markIndex, mark ->
            builder.append("        {\n")
            builder.append("          \"id\": ").append(encodeJsonString(mark.id)).append(",\n")
            builder.append("          \"startLine\": ").append(mark.startLine).append(",\n")
            builder.append("          \"endLine\": ").append(mark.endLine).append(",\n")
            builder.append("          \"state\": ").append(encodeJsonString(mark.state.value)).append(",\n")
            builder.append("          \"textHash\": ").append(encodeJsonString(mark.textHash)).append(",\n")
            builder.append("          \"markedAt\": ").append(encodeJsonString(mark.markedAt)).append('\n')
            builder.append("        }")
            if (markIndex != sortedMarks.lastIndex) {
                builder.append(',')
            }
            builder.append('\n')
        }
        builder.append("      ]\n")
        builder.append("    }")
        if (fileIndex != nonEmptyFiles.lastIndex) {
            builder.append(',')
        }
        builder.append('\n')
    }
    builder.append("  }\n")
    builder.append("}\n")
    return builder.toString()
}

/** Encodes a JSON string using the escaping rules in `spec/README.md`. */
private fun encodeJsonString(value: String): String {
    val builder = StringBuilder(value.length + 2)
    builder.append('"')
    var index = 0
    while (index < value.length) {
        val character = value[index]
        when (character) {
            '"' -> builder.append("\\\"")
            '\\' -> builder.append("\\\\")
            '\b' -> builder.append("\\b")
            '\u000C' -> builder.append("\\f")
            '\n' -> builder.append("\\n")
            '\r' -> builder.append("\\r")
            '\t' -> builder.append("\\t")
            else -> {
                when {
                    character < '\u0020' -> appendUnicodeEscape(builder, character)
                    character.isHighSurrogate() -> {
                        if (index + 1 < value.length && value[index + 1].isLowSurrogate()) {
                            builder.append(character).append(value[index + 1])
                            index += 2
                            continue
                        }
                        appendUnicodeEscape(builder, character)
                    }
                    character.isLowSurrogate() -> appendUnicodeEscape(builder, character)
                    else -> builder.append(character)
                }
            }
        }
        index += 1
    }
    builder.append('"')
    return builder.toString()
}

private fun appendUnicodeEscape(builder: StringBuilder, character: Char) {
    builder.append("\\u").append(character.code.toString(16).padStart(4, '0'))
}

private const val MAX_JSON_NESTING_DEPTH = 128

/**
 * Strict RFC 8259 / ECMAScript JSON grammar check before kotlinx parsing:
 * kotlinx's default reader accepts non-JSON forms such as `+1`, leading zeros,
 * `1.`, raw control characters in strings, and non-JSON escapes even with
 * `isLenient = false`. Only ASCII whitespace is skipped and only standard
 * number/string tokens are accepted, matching `JSON.parse`.
 */
private fun requireStrictJsonSyntax(source: String) {
    StrictJsonSyntaxValidator(source).validate()
}

private class StrictJsonSyntaxValidator(private val source: String) {
    private var position = 0
    private var depth = 0

    fun validate() {
        skipWhitespace()
        parseValue()
        skipWhitespace()
        if (position != source.length) {
            fail("unexpected trailing characters")
        }
    }

    private fun parseValue() {
        if (position >= source.length) {
            fail("expected JSON value")
        }
        when (val character = source[position]) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> parseString()
            't' -> expectLiteral("true")
            'f' -> expectLiteral("false")
            'n' -> expectLiteral("null")
            '-', in '0'..'9' -> parseNumber()
            else -> fail("unexpected character '$character'")
        }
    }

    private fun parseObject() {
        enterContainer()
        position += 1
        skipWhitespace()
        if (consumeIf('}')) {
            exitContainer()
            return
        }
        while (true) {
            skipWhitespace()
            parseString()
            skipWhitespace()
            expect(':')
            skipWhitespace()
            parseValue()
            skipWhitespace()
            if (consumeIf(',')) {
                continue
            }
            if (consumeIf('}')) {
                exitContainer()
                return
            }
            fail("expected ',' or '}' in object")
        }
    }

    private fun parseArray() {
        enterContainer()
        position += 1
        skipWhitespace()
        if (consumeIf(']')) {
            exitContainer()
            return
        }
        while (true) {
            skipWhitespace()
            parseValue()
            skipWhitespace()
            if (consumeIf(',')) {
                continue
            }
            if (consumeIf(']')) {
                exitContainer()
                return
            }
            fail("expected ',' or ']' in array")
        }
    }

    private fun enterContainer() {
        depth += 1
        if (depth > MAX_JSON_NESTING_DEPTH) {
            fail("nesting depth exceeds $MAX_JSON_NESTING_DEPTH")
        }
    }

    private fun exitContainer() {
        depth -= 1
    }

    private fun parseString() {
        expect('"')
        while (position < source.length) {
            val character = source[position]
            position += 1
            when {
                character == '"' -> return
                character == '\\' -> parseEscapeSequence()
                character < '\u0020' -> fail("unescaped control character in string")
            }
        }
        fail("unterminated string")
    }

    private fun parseEscapeSequence() {
        if (position >= source.length) {
            fail("unterminated escape sequence")
        }
        val escape = source[position]
        position += 1
        if (escape == 'u') {
            repeat(4) {
                if (position >= source.length || !isAsciiHexDigit(source[position])) {
                    fail("expected 4 hex digits after \\u")
                }
                position += 1
            }
            return
        }
        if (escape !in "\"\\/bfnrt") {
            fail("invalid escape character '$escape'")
        }
    }

    private fun parseNumber() {
        consumeIf('-')
        if (position >= source.length) {
            fail("expected digit after minus sign")
        }
        when (source[position]) {
            '0' -> {
                position += 1
                if (position < source.length && source[position] in '0'..'9') {
                    fail("leading zeros are not allowed")
                }
            }
            in '1'..'9' -> skipDigits()
            else -> fail("expected digit in number")
        }
        if (consumeIf('.')) {
            requireDigits()
        }
        if (position < source.length && (source[position] == 'e' || source[position] == 'E')) {
            position += 1
            if (position < source.length && (source[position] == '+' || source[position] == '-')) {
                position += 1
            }
            requireDigits()
        }
    }

    private fun skipDigits() {
        while (position < source.length && source[position] in '0'..'9') {
            position += 1
        }
    }

    private fun requireDigits() {
        if (position >= source.length || source[position] !in '0'..'9') {
            fail("expected digit in number")
        }
        skipDigits()
    }

    private fun expectLiteral(literal: String) {
        if (!source.startsWith(literal, position)) {
            fail("expected literal $literal")
        }
        position += literal.length
    }

    private fun skipWhitespace() {
        while (position < source.length) {
            when (source[position]) {
                ' ', '\t', '\n', '\r' -> position += 1
                else -> return
            }
        }
    }

    private fun expect(character: Char) {
        if (position >= source.length || source[position] != character) {
            fail("expected '$character'")
        }
        position += 1
    }

    private fun consumeIf(character: Char): Boolean {
        if (position < source.length && source[position] == character) {
            position += 1
            return true
        }
        return false
    }

    private fun isAsciiHexDigit(character: Char): Boolean {
        return character in '0'..'9' || character in 'a'..'f' || character in 'A'..'F'
    }

    private fun fail(reason: String): Nothing {
        throw IllegalArgumentException("Invalid JSON at position $position: $reason")
    }
}
