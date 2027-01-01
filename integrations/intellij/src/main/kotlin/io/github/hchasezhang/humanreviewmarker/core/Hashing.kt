package io.github.hchasezhang.humanreviewmarker.core

import java.security.MessageDigest

private val HEX_DIGITS = "0123456789abcdef".toCharArray()

fun sha256Prefixed(text: String): String {
    val utf8Text = replaceUnpairedSurrogates(text)
    val digest = MessageDigest.getInstance("SHA-256").digest(utf8Text.toByteArray(Charsets.UTF_8))
    val hex = CharArray(digest.size * 2)
    for (index in digest.indices) {
        val byte = digest[index].toInt() and 0xFF
        hex[index * 2] = HEX_DIGITS[byte ushr 4]
        hex[index * 2 + 1] = HEX_DIGITS[byte and 0x0F]
    }
    return "sha256:${String(hex)}"
}

/**
 * Aligns UTF-8 encoding with JavaScript/Node UTF-8 (WHATWG): paired surrogates
 * encode as their code point while each unpaired surrogate encodes as U+FFFD
 * instead of Java's default ASCII '?' replacement.
 */
private fun replaceUnpairedSurrogates(text: String): String {
    if (text.none { it.isSurrogate() }) {
        return text
    }
    val builder = StringBuilder(text.length)
    var index = 0
    while (index < text.length) {
        val character = text[index]
        when {
            character.isHighSurrogate() -> {
                if (index + 1 < text.length && text[index + 1].isLowSurrogate()) {
                    builder.append(character).append(text[index + 1])
                    index += 2
                } else {
                    builder.append('\uFFFD')
                    index += 1
                }
            }
            character.isLowSurrogate() -> {
                builder.append('\uFFFD')
                index += 1
            }
            else -> {
                builder.append(character)
                index += 1
            }
        }
    }
    return builder.toString()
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
