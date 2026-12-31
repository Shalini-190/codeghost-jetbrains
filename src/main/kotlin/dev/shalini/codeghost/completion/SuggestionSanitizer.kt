package dev.shalini.codeghost.completion

object SuggestionSanitizer {

    private val openingFenceRegex = Regex("^```[a-zA-Z0-9_-]*\\r?\\n")
    private val closingFenceRegex = Regex("\\r?\\n```\\s*$")

    fun sanitize(
        rawSuggestion: String,
        prefix: String,
        suffix: String,
        singleLineOnly: Boolean = false,
        maxLines: Int = 14
    ): String {
        if (rawSuggestion.isBlank()) return ""

        var cleaned = rawSuggestion
            .replace("\r\n", "\n")
            .trimStart('\r')

        cleaned = stripMarkdownFences(cleaned)
        if (cleaned.isBlank()) return ""

        // Drop accidental echo of the trailing prefix line(s).
        cleaned = stripEchoedPrefix(cleaned, prefix)

        // Single-line mode keeps only the first non-empty line unless line starts with newline.
        if (singleLineOnly) {
            val firstBreak = cleaned.indexOf('\n')
            if (firstBreak >= 0) {
                val firstLine = cleaned.substring(0, firstBreak)
                cleaned = if (firstLine.isNotEmpty()) {
                    firstLine
                } else {
                    cleaned.lineSequence().drop(1).firstOrNull()?.let { "\n$it" }.orEmpty()
                }
            }
        } else {
            val lines = cleaned.split('\n')
            if (lines.size > maxLines) {
                cleaned = lines.take(maxLines).joinToString("\n")
            }
        }

        // Remove overlapping suffix so we do not duplicate closing brackets or trailing tokens.
        cleaned = stripSuffixOverlap(cleaned, suffix)

        return if (cleaned.isBlank()) "" else cleaned.trimEnd()
    }

    private fun stripMarkdownFences(text: String): String {
        var result = text
        if (result.startsWith("```")) {
            result = result.replaceFirst(openingFenceRegex, "")
        }
        result = result.replace(closingFenceRegex, "")
        val middleFence = result.indexOf("\n```")
        if (middleFence >= 0) {
            result = result.substring(0, middleFence)
        }
        return result
    }

    private fun stripEchoedPrefix(suggestion: String, prefix: String): String {
        val lastLine = prefix.substringAfterLast('\n')
        if (lastLine.isNotBlank() && suggestion.startsWith(lastLine)) {
            return suggestion.removePrefix(lastLine)
        }
        val tailChars = prefix.takeLast(80).trimStart()
        if (tailChars.length >= 6 && suggestion.startsWith(tailChars)) {
            return suggestion.removePrefix(tailChars)
        }
        return suggestion
    }

    private fun stripSuffixOverlap(suggestion: String, suffix: String): String {
        val trimmedSuffixLine = suffix.lineSequence().firstOrNull()?.trimStart().orEmpty()
        if (trimmedSuffixLine.isEmpty()) return suggestion

        val maxCheck = minOf(suggestion.length, trimmedSuffixLine.length)
        for (overlap in maxCheck downTo 1) {
            if (suggestion.endsWith(trimmedSuffixLine.substring(0, overlap))) {
                return suggestion.substring(0, suggestion.length - overlap)
            }
        }

        val fullSuffixHead = suffix.trimStart().take(120)
        if (fullSuffixHead.length >= 3) {
            val maxBlock = minOf(suggestion.length, fullSuffixHead.length)
            for (overlap in maxBlock downTo 3) {
                if (suggestion.endsWith(fullSuffixHead.substring(0, overlap))) {
                    return suggestion.substring(0, suggestion.length - overlap)
                }
            }
        }
        return suggestion
    }
}
