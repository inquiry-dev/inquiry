package io.github.inquirydev

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** The ID must be nonblank and unique within the response. Arguments are a JSON object. */
@Serializable
data class ToolCall(val id: String, val name: String, val arguments: String) {
    /** Validate a complete argument object before releasing any call in the response. */
    fun parseArguments(): JsonObject {
        val parsed = Json.parseToJsonElement(arguments)
        require(parsed is JsonObject && arguments.hasValidJsonTokens()) { "Invalid tool arguments" }
        return parsed
    }
}

private const val jsonSeparators = " \t\r\n{}[],:"
private val jsonLiteral = Regex("""(?:true|false|null|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)""")

// The JSON tree parser checks structure but also accepts unquoted words as values.
private fun String.hasValidJsonTokens(): Boolean {
    var position = 0
    while (position < length) {
        val first = this[position++]
        when {
            first in jsonSeparators -> Unit
            first == '"' -> {
                while (position < length) {
                    val char = this[position++]
                    if (char == '"') break
                    if (char < ' ') return false
                    if (char == '\\') position++
                }
            }
            else -> {
                val start = position - 1
                while (position < length && this[position] !in jsonSeparators) position++
                if (!jsonLiteral.matches(substring(start, position))) return false
            }
        }
    }
    return true
}
