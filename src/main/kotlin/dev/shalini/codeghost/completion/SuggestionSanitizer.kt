package dev.shalini.codeghost.completion

object SuggestionSanitizer {

    private val openingFenceRegex = Regex("^\\s*```[a-zA-Z0-9_-]*\\r?\\n")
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

        cleaned = stripEchoedPrefix(cleaned, prefix)
        if (cleaned.isBlank()) return ""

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

        cleaned = stripSuffixOverlap(cleaned, suffix)
        return if (cleaned.isBlank()) "" else cleaned.trimEnd()
    }

    private fun stripMarkdownFences(text: String): String {
        var result = text
        if (openingFenceRegex.containsMatchIn(result)) {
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
        // Trim partial identifier / expression overlap when caret is mid-token (e.g. `Calc` -> `Calculator.sum()`).
        val partialToken = lastLine.takeLastWhile { it.isLetterOrDigit() || it == '_' || it == '.' }
        if (partialToken.length >= 2 && suggestion.startsWith(partialToken)) {
            return suggestion.removePrefix(partialToken)
        }
        return suggestion
    }

    private fun stripSuffixOverlap(suggestion: String, suffix: String): String {
        val trimmedSuffixLine = suffix.lineSequence().firstOrNull()?.trimStart().orEmpty()
        if (trimmedSuffixLine.isEmpty()) return suggestion

        val maxCheck = minOf(suggestion.length, trimmedSuffixLine.length)
        for (overlap in maxCheck downTo 1) {
            val candidateOverlap = trimmedSuffixLine.substring(0, overlap)
            if (!suggestion.endsWith(candidateOverlap)) continue

            val stripped = suggestion.substring(0, suggestion.length - overlap)
            // Do not delete closing delimiters that were opened inside `suggestion` itself.
            if (overlap == 1 && candidateOverlap[0] in setOf(')', ']', '}', '"', '\'')) {
                if (!bracketsBalancedAfterStrip(stripped, candidateOverlap[0])) {
                    continue
                }
            }
            return stripped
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

    private fun bracketsBalancedAfterStrip(text: String, strippedClosingChar: Char): Boolean {
        val pair = when (strippedClosingChar) {
            ')' -> '(' to ')'
            ']' -> '[' to ']'
            '}' -> '{' to '}'
            else -> return countChar(text, strippedClosingChar) % 2 == 0
        }
        var balance = 0
        for (ch in text) {
            if (ch == pair.first) balance++
            else if (ch == pair.second) balance--
        }
        return balance <= 0
    }

    private fun countChar(text: String, target: Char): Int = text.count { it == target }
}
