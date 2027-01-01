package io.github.hchasezhang.humanreviewmarker.vectors

import io.github.hchasezhang.humanreviewmarker.core.FileMarks
import io.github.hchasezhang.humanreviewmarker.core.LinePosition
import io.github.hchasezhang.humanreviewmarker.core.Mark
import io.github.hchasezhang.humanreviewmarker.core.MarkDraft
import io.github.hchasezhang.humanreviewmarker.core.MarkState
import io.github.hchasezhang.humanreviewmarker.core.MarkOperationContext
import io.github.hchasezhang.humanreviewmarker.core.MarksFile
import io.github.hchasezhang.humanreviewmarker.core.OpenSourceDocumentSnapshot
import io.github.hchasezhang.humanreviewmarker.core.Selection
import io.github.hchasezhang.humanreviewmarker.core.StaleMarkCleanupInput
import io.github.hchasezhang.humanreviewmarker.core.TextChange
import io.github.hchasezhang.humanreviewmarker.core.applyDraftChanges
import io.github.hchasezhang.humanreviewmarker.core.applyMarkState
import io.github.hchasezhang.humanreviewmarker.core.applyTextChangesToMarks
import io.github.hchasezhang.humanreviewmarker.core.clearAllInDraft
import io.github.hchasezhang.humanreviewmarker.core.clearMarksInRange
import io.github.hchasezhang.humanreviewmarker.core.clearRangeInDraft
import io.github.hchasezhang.humanreviewmarker.core.computeLineChanges
import io.github.hchasezhang.humanreviewmarker.core.createMarkDraft
import io.github.hchasezhang.humanreviewmarker.core.hashMarkedLines
import io.github.hchasezhang.humanreviewmarker.core.isMarksStoragePath
import io.github.hchasezhang.humanreviewmarker.core.isPathAtOrUnder
import io.github.hchasezhang.humanreviewmarker.core.mapRelativePathUnderRename
import io.github.hchasezhang.humanreviewmarker.core.markRangeInDraft
import io.github.hchasezhang.humanreviewmarker.core.mergeMarksOnSave
import io.github.hchasezhang.humanreviewmarker.core.normalizeMarks
import io.github.hchasezhang.humanreviewmarker.core.normalizeTextForComparison
import io.github.hchasezhang.humanreviewmarker.core.parseMarksFile
import io.github.hchasezhang.humanreviewmarker.core.resolveDocumentState
import io.github.hchasezhang.humanreviewmarker.core.selectionToLineRange
import io.github.hchasezhang.humanreviewmarker.core.serializeMarksFile
import io.github.hchasezhang.humanreviewmarker.core.shouldPruneStaleMarks
import io.github.hchasezhang.humanreviewmarker.core.splitSourceTextLines
import io.github.hchasezhang.humanreviewmarker.core.validateMarksAgainstLines
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.io.File

private val json = Json

class VectorsTest {

    @TestFactory
    fun specVectors(): List<DynamicTest> {
        val vectorsDirectory = locateVectorsDirectory()
        val vectorFiles = vectorsDirectory.listFiles { file -> file.isFile && file.name.endsWith(".json") }
            ?.sortedBy { it.name }
            ?: error("Cannot read vectors from $vectorsDirectory")

        val tests = mutableListOf<DynamicTest>()
        for (vectorFile in vectorFiles) {
            val root = json.parseToJsonElement(vectorFile.readText(Charsets.UTF_8)).jsonObject
            val fileName = vectorFile.name

            tests.add(
                DynamicTest.dynamicTest("$fileName :: uses vector format version 1") {
                    assertEquals(JsonPrimitive(1), root["version"])
                },
            )

            for (caseElement in root["cases"]?.jsonArray ?: error("$fileName has no cases")) {
                val vectorCase = caseElement.jsonObject
                val operation = vectorCase.getString("operation")
                val caseName = vectorCase.getString("name")
                tests.add(
                    DynamicTest.dynamicTest("$fileName :: $operation :: $caseName") {
                        val actual = actualForCase(vectorCase)
                        assertEquals(vectorCase["expected"], actual)
                    },
                )
            }
        }
        return tests
    }

    private fun actualForCase(vectorCase: JsonObject): JsonElement {
        val operation = vectorCase.getString("operation")
        val input = vectorCase["input"]?.jsonObject ?: JsonObject(emptyMap())

        return when (operation) {
            "hash-marked-lines" -> buildJsonObject {
                put(
                    "textHash",
                    hashMarkedLines(input.getStringList("lines"), input.getInt("startLine"), input.getInt("endLine")),
                )
            }
            "normalize-text-for-comparison" -> buildJsonObject {
                put("text", normalizeTextForComparison(input.getString("text")))
            }
            "split-source-text-lines" -> buildJsonObject {
                put("lines", stringListToJson(splitSourceTextLines(input.getString("sourceText"))))
            }
            "resolve-document-state" -> buildJsonObject {
                put(
                    "state",
                    resolveDocumentState(
                        input.getBoolean("isDirty"),
                        input.getString("bufferText"),
                        input.getString("sourceText"),
                    ).value,
                )
            }
            "compute-line-changes" -> buildJsonObject {
                put(
                    "changes",
                    textChangesToJson(
                        computeLineChanges(input.getStringList("beforeLines"), input.getStringList("afterLines")),
                    ),
                )
            }
            "apply-text-changes-to-marks" -> buildJsonObject {
                put(
                    "marks",
                    marksToJson(
                        applyTextChangesToMarks(
                            parseMarks(input.getJsonArray("marks")),
                            parseTextChanges(input.getJsonArray("changes")),
                            input.getStringList("linesAfter"),
                        ),
                    ),
                )
            }
            "validate-marks-against-lines" -> buildJsonObject {
                put(
                    "marks",
                    marksToJson(
                        validateMarksAgainstLines(
                            parseMarks(input.getJsonArray("marks")),
                            input.getStringList("lines"),
                        ),
                    ),
                )
            }
            "normalize-marks" -> buildJsonObject {
                put(
                    "marks",
                    marksToJson(
                        normalizeMarks(
                            parseMarks(input.getJsonArray("marks")),
                            input.getStringList("lines"),
                        ),
                    ),
                )
            }
            "apply-mark-state" -> buildJsonObject {
                val lines = input.getStringList("lines")
                val marks = parseMarks(input.getJsonArray("marks"))
                val newIds = input.getStringList("newIds")
                val result = withNewIds(newIds) { newId ->
                    applyMarkState(
                        marks,
                        lines,
                        input.getInt("startLine"),
                        input.getInt("endLine"),
                        parseMarkState(input.getString("state")),
                        MarkOperationContext(input.getString("now"), newId),
                    )
                }
                put("marks", marksToJson(result))
            }
            "clear-marks-in-range" -> buildJsonObject {
                val lines = input.getStringList("lines")
                val marks = parseMarks(input.getJsonArray("marks"))
                val newIds = input.getStringList("newIds")
                val result = withNewIds(newIds) { newId ->
                    clearMarksInRange(marks, lines, input.getInt("startLine"), input.getInt("endLine"), newId)
                }
                put("marks", marksToJson(result))
            }
            "create-mark-draft" -> buildJsonObject {
                put("draft", draftToJson(createMarkDraft(parseMarks(input.getJsonArray("baselineMarks")))))
            }
            "apply-draft-changes" -> buildJsonObject {
                put(
                    "draft",
                    draftToJson(
                        applyDraftChanges(
                            parseDraft(input.getJsonObject("draft")),
                            parseTextChanges(input.getJsonArray("changes")),
                            input.getStringList("linesAfter"),
                        ),
                    ),
                )
            }
            "mark-range-in-draft" -> buildJsonObject {
                val draft = parseDraft(input.getJsonObject("draft"))
                val lines = input.getStringList("lines")
                val newIds = input.getStringList("newIds")
                val result = withNewIds(newIds) { newId ->
                    markRangeInDraft(
                        draft,
                        lines,
                        input.getInt("startLine"),
                        input.getInt("endLine"),
                        parseMarkState(input.getString("state")),
                        MarkOperationContext(input.getString("now"), newId),
                    )
                }
                put("draft", draftToJson(result))
            }
            "clear-range-in-draft" -> buildJsonObject {
                val draft = parseDraft(input.getJsonObject("draft"))
                val lines = input.getStringList("lines")
                val newIds = input.getStringList("newIds")
                val result = withNewIds(newIds) { newId ->
                    clearRangeInDraft(draft, lines, input.getInt("startLine"), input.getInt("endLine"), newId)
                }
                put("draft", draftToJson(result))
            }
            "clear-all-in-draft" -> buildJsonObject {
                put("draft", draftToJson(clearAllInDraft(parseDraft(input.getJsonObject("draft")))))
            }
            "merge-marks-on-save" -> buildJsonObject {
                put(
                    "marks",
                    marksToJson(
                        mergeMarksOnSave(
                            parseMarks(input.getJsonArray("latestMarks")),
                            parseDraft(input.getJsonObject("draft")),
                            input.getStringList("savedLines"),
                        ),
                    ),
                )
            }
            "parse-marks-file" -> {
                try {
                    val parsed = parseMarksFile(input.getString("raw"))
                    buildJsonObject {
                        put("ok", true)
                        put("file", marksFileToJson(parsed))
                    }
                } catch (_: IllegalArgumentException) {
                    buildJsonObject {
                        put("ok", false)
                    }
                }
            }
            "serialize-marks-file" -> buildJsonObject {
                put("content", serializeMarksFile(parseMarksFileInput(input.getJsonObject("file"))))
            }
            "selection-to-line-range" -> buildJsonObject {
                val startElement = input.getJsonObject("start")
                val endElement = input.getJsonObject("end")
                val range = selectionToLineRange(
                    Selection(
                        LinePosition(startElement.getInt("line"), startElement.getInt("character")),
                        LinePosition(endElement.getInt("line"), endElement.getInt("character")),
                    ),
                )
                put(
                    "range",
                    if (range == null) {
                        JsonNull
                    } else {
                        buildJsonObject {
                            put("startLine", range.startLine)
                            put("endLine", range.endLine)
                        }
                    },
                )
            }
            "is-marks-storage-path" -> buildJsonObject {
                put("result", isMarksStoragePath(input.getString("relativePath")))
            }
            "is-path-at-or-under" -> buildJsonObject {
                put("result", isPathAtOrUnder(input.getString("filePath"), input.getString("basePath")))
            }
            "map-relative-path-under-rename" -> buildJsonObject {
                val mapped = mapRelativePathUnderRename(
                    input.getString("relativePath"),
                    input.getString("oldRelativePath"),
                    input.getString("newRelativePath"),
                )
                put("result", if (mapped == null) JsonNull else JsonPrimitive(mapped))
            }
            "should-prune-stale-marks" -> buildJsonObject {
                val documentElement = input["document"]
                val documentSnapshot = if (documentElement == null || documentElement is JsonNull) {
                    null
                } else {
                    val documentObject = documentElement.jsonObject
                    OpenSourceDocumentSnapshot(
                        documentObject.getBoolean("isDirty"),
                        documentObject.getString("bufferText"),
                        documentObject.getString("sourceText"),
                    )
                }
                val result = shouldPruneStaleMarks(
                    StaleMarkCleanupInput(
                        input.getString("relativePath"),
                        input.getBoolean("hasMarks"),
                        documentSnapshot,
                    ),
                )
                put("result", result)
            }
            else -> throw AssertionError("Unknown vector operation: $operation")
        }
    }

    private fun locateVectorsDirectory(): File {
        var directory: File? = File(System.getProperty("user.dir")).absoluteFile
        while (directory != null) {
            val candidate = File(directory, "spec/vectors")
            if (candidate.isDirectory) {
                return candidate
            }
            directory = directory.parentFile
        }
        throw IllegalStateException("Cannot locate spec/vectors from ${System.getProperty("user.dir")}")
    }
}

private fun <T> withNewIds(ids: List<String>, action: (() -> String) -> T): T {
    var index = 0
    val newId: () -> String = {
        if (index >= ids.size) {
            throw AssertionError("Vector ran out of newIds.")
        }
        ids[index++]
    }
    val result = action(newId)
    if (index != ids.size) {
        throw AssertionError("Vector consumed $index of ${ids.size} newIds.")
    }
    return result
}

private fun JsonObject.getString(key: String): String = requireNotNull(this[key]) { "Missing $key" }.jsonPrimitive.content

private fun JsonObject.getInt(key: String): Int = requireNotNull(this[key]) { "Missing $key" }.jsonPrimitive.content.toInt()

private fun JsonObject.getBoolean(key: String): Boolean =
    requireNotNull(this[key]) { "Missing $key" }.jsonPrimitive.content.toBoolean()

private fun JsonObject.getJsonArray(key: String): JsonArray = requireNotNull(this[key]) { "Missing $key" }.jsonArray

private fun JsonObject.getJsonObject(key: String): JsonObject = requireNotNull(this[key]) { "Missing $key" }.jsonObject

private fun JsonObject.getStringList(key: String): List<String> =
    requireNotNull(this[key]) { "Missing $key" }.jsonArray.map { it.jsonPrimitive.content }

private fun parseMarkState(value: String): MarkState =
    MarkState.fromValue(value) ?: throw AssertionError("Unknown mark state: $value")

private fun parseMarks(array: JsonArray): List<Mark> = array.map { element ->
    val markObject = element.jsonObject
    Mark(
        id = markObject.getString("id"),
        startLine = markObject.getInt("startLine"),
        endLine = markObject.getInt("endLine"),
        state = parseMarkState(markObject.getString("state")),
        textHash = markObject.getString("textHash"),
        markedAt = markObject.getString("markedAt"),
    )
}

private fun parseTextChanges(array: JsonArray): List<TextChange> = array.map { element ->
    val changeObject = element.jsonObject
    TextChange(
        startLine = changeObject.getInt("startLine"),
        startCharacter = changeObject.getInt("startCharacter"),
        endLine = changeObject.getInt("endLine"),
        endCharacter = changeObject.getInt("endCharacter"),
        text = changeObject.getString("text"),
    )
}

private fun parseDraft(draftObject: JsonObject): MarkDraft = MarkDraft(
    marks = parseMarks(draftObject.getJsonArray("marks")),
    baseIds = draftObject.getStringList("baseIds").toSet(),
    localIds = draftObject.getStringList("localIds").toSet(),
)

private fun parseMarksFileInput(fileObject: JsonObject): MarksFile {
    val version = fileObject.getInt("version")
    val files = linkedMapOf<String, FileMarks>()
    for ((path, entryElement) in fileObject.getJsonObject("files")) {
        val marks = parseMarks(entryElement.jsonObject.getJsonArray("marks"))
        files[path] = FileMarks(marks)
    }
    return MarksFile(version = version, files = files)
}

private fun markToJson(mark: Mark): JsonObject = buildJsonObject {
    put("id", mark.id)
    put("startLine", mark.startLine)
    put("endLine", mark.endLine)
    put("state", mark.state.value)
    put("textHash", mark.textHash)
    put("markedAt", mark.markedAt)
}

private fun marksToJson(marks: List<Mark>): JsonArray = buildJsonArray {
    for (mark in marks) {
        add(markToJson(mark))
    }
}

private fun draftToJson(draft: MarkDraft): JsonObject = buildJsonObject {
    put("marks", marksToJson(draft.marks))
    put("baseIds", stringListToJson(draft.baseIds.sorted()))
    put("localIds", stringListToJson(draft.localIds.sorted()))
}

private fun textChangesToJson(changes: List<TextChange>): JsonArray = buildJsonArray {
    for (change in changes) {
        add(
            buildJsonObject {
                put("startLine", change.startLine)
                put("startCharacter", change.startCharacter)
                put("endLine", change.endLine)
                put("endCharacter", change.endCharacter)
                put("text", change.text)
            },
        )
    }
}

private fun marksFileToJson(file: MarksFile): JsonObject = buildJsonObject {
    put("version", file.version)
    put(
        "files",
        buildJsonObject {
            for ((path, fileMarks) in file.files) {
                put(
                    path,
                    buildJsonObject {
                        put("marks", marksToJson(fileMarks.marks))
                    },
                )
            }
        },
    )
}

private fun stringListToJson(values: List<String>): JsonArray = buildJsonArray {
    for (value in values) {
        add(JsonPrimitive(value))
    }
}
