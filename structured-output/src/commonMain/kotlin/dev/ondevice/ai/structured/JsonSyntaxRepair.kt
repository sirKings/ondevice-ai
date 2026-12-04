package dev.ondevice.ai.structured

/**
 * Removes only an entire JSON markdown fence and unambiguous trailing commas.
 * A non-null candidate still requires strict parsing and schema validation.
 */
internal fun repairJsonSyntax(
    text: String,
    limits: StructuredOutputLimits,
): String? {
    if (text.length > limits.maxCharacters) return null
    val fenced = jsonFenceContent(text)
    val start = fenced?.first ?: 0
    val end = fenced?.second ?: text.length
    var inString = false
    var escaped = false
    var previousSignificant: Char? = null
    var copiedUntil = start
    var output: StringBuilder? = null
    var position = start
    while (position < end) {
        val character = text[position]
        if (inString) {
            when {
                escaped -> escaped = false
                character == '\\' -> escaped = true
                character == '"' -> {
                    inString = false
                    previousSignificant = '"'
                }
            }
        } else {
            if (character == '`' && end - position >= 3 && text.startsWith("```", position)) {
                // Additional fence markers make an outer fence ambiguous. JSON
                // strings containing backticks remain untouched by this check.
                return null
            }
            when {
                character == '"' -> inString = true
                character == ',' -> {
                    var next = position + 1
                    while (next < end && isJsonWhitespace(text[next])) next++
                    if (endsJsonValue(previousSignificant) && next < end && (text[next] == ']' || text[next] == '}')) {
                        val builder = output ?: StringBuilder().also { output = it }
                        builder.append(text, copiedUntil, position)
                        copiedUntil = position + 1
                    }
                    // Keep the original comma as the previous token. A second
                    // comma never becomes a removable trailing comma in this pass.
                    previousSignificant = ','
                }
                !isJsonWhitespace(character) -> previousSignificant = character
            }
        }
        position++
    }
    return when {
        output != null -> output.append(text, copiedUntil, end).toString()
        fenced != null -> text.substring(start, end)
        else -> null
    }
}

private fun endsJsonValue(character: Char?): Boolean =
    character == '"' ||
        character == ']' ||
        character == '}' ||
        (character != null && character in '0'..'9') ||
        character == 'e' ||
        character == 'l'

/** Returns content bounds only for one whole fence with no non-whitespace prefix or suffix. */
private fun jsonFenceContent(text: String): Pair<Int, Int>? {
    var start = 0
    while (start < text.length && isJsonWhitespace(text[start])) start++
    var end = text.length
    while (end > start && isJsonWhitespace(text[end - 1])) end--
    if (end - start < 6 || !text.startsWith("```", start) || !text.startsWith("```", end - 3)) return null

    var openingEnd = start + 3
    while (openingEnd < end && text[openingEnd] != '\r' && text[openingEnd] != '\n') openingEnd++
    if (openingEnd == end) return null
    val label = text.substring(start + 3, openingEnd).trim(' ', '\t')
    if (label.isNotEmpty() && !label.equals("json", ignoreCase = true)) return null
    var contentStart = openingEnd + 1
    if (text[openingEnd] == '\r' && contentStart < end && text[contentStart] == '\n') contentStart++

    val closingStart = end - 3
    var closingLineStart = closingStart
    while (closingLineStart > contentStart && text[closingLineStart - 1] != '\r' && text[closingLineStart - 1] != '\n') closingLineStart--
    if (closingLineStart < contentStart) return null
    for (position in closingLineStart until closingStart) {
        if (text[position] != ' ' && text[position] != '\t') return null
    }
    if (closingLineStart == contentStart && closingStart != contentStart) return null
    var contentEnd = closingLineStart
    while (contentStart < contentEnd && isJsonWhitespace(text[contentStart])) contentStart++
    while (contentEnd > contentStart && isJsonWhitespace(text[contentEnd - 1])) contentEnd--
    return contentStart to contentEnd
}
