package org.mobileharness.app.model

import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader

/** Diagnostic only. Never returns source text, keys, values, excerpts or exception messages. */
internal object ArgumentSyntaxInspection {
    private val number = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
    private const val MAX_CHARS = 65_536
    private const val MAX_TOKENS = 48

    data class Result(val syntax: ProtocolArgumentSyntax, val tokens: List<ProtocolArgumentToken>,
        val reference: ProtocolJsonReference)

    fun inspect(text: String): Result {
        val tokens = mutableListOf<ProtocolArgumentToken>()
        var syntax = ProtocolArgumentSyntax.OTHER
        var index = 0
        fun token(value: ProtocolArgumentToken) { tokens.add(value) }
        while (index < text.length && index < MAX_CHARS && tokens.size < MAX_TOKENS) {
            val char = text[index]
            if (char in " \t\r\n") { index++; continue }
            if (char == '"' || char == '\'') {
                val quote = char
                token(if (quote == '"') ProtocolArgumentToken.STRING else ProtocolArgumentToken.SINGLE_QUOTED_STRING)
                if (quote == '\'') syntax = ProtocolArgumentSyntax.SINGLE_QUOTED_STRING
                index++
                var closed = false
                while (index < text.length && index < MAX_CHARS) {
                    val current = text[index++]
                    if (current == quote) { closed = true; break }
                    if (current.code < 0x20) syntax = ProtocolArgumentSyntax.UNESCAPED_CONTROL_IN_STRING
                    if (current == '\\' && index < text.length && index < MAX_CHARS) {
                        val escape = text[index++]
                        if (escape !in "\"\\/bfnrtu") syntax = ProtocolArgumentSyntax.INVALID_STRING_ESCAPE
                        if (escape == 'u') {
                            repeat(4) {
                                if (index >= text.length || index >= MAX_CHARS || text[index].digitToIntOrNull(16) == null)
                                    syntax = ProtocolArgumentSyntax.INVALID_STRING_ESCAPE
                                else index++
                            }
                        }
                    }
                }
                if (!closed && syntax == ProtocolArgumentSyntax.OTHER) syntax = ProtocolArgumentSyntax.UNTERMINATED_STRING
                continue
            }
            if (char.isDigit() || (char == '-' && index + 1 < text.length && text[index + 1].isDigit())) {
                val match = number.matchAt(text, index)
                if (match != null) { token(ProtocolArgumentToken.NUMBER); index = match.range.last + 1; continue }
            }
            if (char.isLetter() || char == '_') {
                val start = index++
                while (index < text.length && index < MAX_CHARS && (text[index].isLetterOrDigit() || text[index] == '_')) index++
                token(when (text.substring(start, index)) {
                    "true" -> ProtocolArgumentToken.TRUE
                    "false" -> ProtocolArgumentToken.FALSE
                    "null" -> ProtocolArgumentToken.NULL
                    else -> ProtocolArgumentToken.IDENTIFIER
                })
                continue
            }
            token(when (char) {
                '{' -> ProtocolArgumentToken.OBJECT_OPEN
                '}' -> ProtocolArgumentToken.OBJECT_CLOSE
                '[' -> ProtocolArgumentToken.ARRAY_OPEN
                ']' -> ProtocolArgumentToken.ARRAY_CLOSE
                ':' -> ProtocolArgumentToken.COLON
                ',' -> ProtocolArgumentToken.COMMA
                '(' -> ProtocolArgumentToken.PAREN_OPEN
                ')' -> ProtocolArgumentToken.PAREN_CLOSE
                '=' -> ProtocolArgumentToken.EQUAL
                '+', '-', '*', '/', '%' -> ProtocolArgumentToken.ARITHMETIC_OPERATOR
                '`' -> ProtocolArgumentToken.BACKTICK
                '\uFEFF' -> ProtocolArgumentToken.BOM
                '\u201C', '\u201D', '\u2018', '\u2019' -> ProtocolArgumentToken.NON_JSON_QUOTE
                else -> ProtocolArgumentToken.OTHER
            })
            index++
        }
        if (index < text.length) token(ProtocolArgumentToken.DIAGNOSTIC_LIMIT)
        if (syntax == ProtocolArgumentSyntax.OTHER && tokens.any {
                it in setOf(ProtocolArgumentToken.ARITHMETIC_OPERATOR, ProtocolArgumentToken.PAREN_OPEN,
                    ProtocolArgumentToken.PAREN_CLOSE, ProtocolArgumentToken.EQUAL) })
            syntax = ProtocolArgumentSyntax.OUTSIDE_STRING_EXPRESSION
        val reference = if (text.length > MAX_CHARS) ProtocolJsonReference.NOT_CHECKED_SIZE_LIMIT else try {
            JsonReader(StringReader(text)).use { reader ->
                reader.strictness = Strictness.STRICT
                JsonParser.parseReader(reader)
                if (reader.peek() == JsonToken.END_DOCUMENT) ProtocolJsonReference.ACCEPTED else ProtocolJsonReference.REJECTED
            }
        } catch (_: Exception) { ProtocolJsonReference.REJECTED }
        return Result(syntax, tokens.toList(), reference)
    }
}
