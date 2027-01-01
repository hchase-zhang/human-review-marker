package io.github.hchasezhang.humanreviewmarker.core

import java.security.MessageDigest

private val HEX_DIGITS = "0123456789abcdef".toCharArray()

fun sha256Prefixed(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    val hex = CharArray(digest.size * 2)
    for (index in digest.indices) {
        val byte = digest[index].toInt() and 0xFF
        hex[index * 2] = HEX_DIGITS[byte ushr 4]
        hex[index * 2 + 1] = HEX_DIGITS[byte and 0x0F]
    }
    return "sha256:${String(hex)}"
}

/** Hash the text of lines [startLine, endLine] (inclusive), joined with "\n". */
fun hashMarkedLines(lines: List<String>, startLine: Int, endLine: Int): String {
    val text = if (endLine < startLine) {
        ""
    } else {
        (startLine..endLine).joinToString("\n") { lines[it] }
    }
    return sha256Prefixed(text)
}
