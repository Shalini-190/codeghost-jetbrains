package dev.shalini.codeghost.context

import kotlin.math.min

data class CrossFileCandidate(
    val path: String,
    val content: String,
    val recencyRank: Int
)

data class CrossFileSnippet(
    val path: String,
    val snippet: String,
    val relevanceScore: Double
)

data class CompletionContext(
    val filePath: String,
    val languageId: String,
    val prefix: String,
    val suffix: String,
    val crossFileSnippets: List<CrossFileSnippet>
)

object ContextBuilder {

    private val identifierRegex = Regex("[A-Za-z_][A-Za-z0-9_]{2,}")
    private val stopWords = setOf(
        "val", "var", "fun", "class", "object", "interface", "return", "import",
        "package", "from", "def", "self", "none", "true", "false", "null", "void",
        "public", "private", "protected", "static", "final", "const", "let", "async",
        "await", "override", "string", "int", "boolean", "list", "map", "for", "while"
    )

    fun build(
        filePath: String,
        languageId: String,
        documentText: String,
        caretOffset: Int,
        openFiles: List<CrossFileCandidate> = emptyList(),
        maxPrefixChars: Int = 3500,
        maxSuffixChars: Int = 1200,
        maxCrossFileSnippets: Int = 3,
        maxSnippetChars: Int = 700
    ): CompletionContext {
        val safeOffset = caretOffset.coerceIn(0, documentText.length)
        val rawPrefix = documentText.substring(0, safeOffset)
        val rawSuffix = documentText.substring(safeOffset)

        val boundedPrefix = preserveHeaderAndTail(rawPrefix, maxPrefixChars)
        val boundedSuffix = if (rawSuffix.length <= maxSuffixChars) {
            rawSuffix
        } else {
            rawSuffix.substring(0, maxSuffixChars)
        }

        val queryWindow = rawPrefix.takeLast(min(1000, rawPrefix.length))
        val queryIdentifiers = extractIdentifiers(queryWindow)

        val rankedSnippets = openFiles
            .asSequence()
            .filter { it.path != filePath && it.content.isNotBlank() }
            .map { candidate ->
                val candidateIds = extractIdentifiers(candidate.content.take(4000))
                val overlap = jaccardScore(queryIdentifiers, candidateIds)
                val recencyBonus = 1.0 / (candidate.recencyRank.coerceAtLeast(0) + 2.0)
                val score = overlap * 0.75 + recencyBonus * 0.25
                CrossFileSnippet(
                    path = candidate.path,
                    snippet = extractRelevantSlice(candidate.content, queryIdentifiers, maxSnippetChars),
                    relevanceScore = score
                )
            }
            .sortedByDescending { it.relevanceScore }
            .take(maxCrossFileSnippets.coerceAtLeast(0))
            .toList()

        return CompletionContext(
            filePath = filePath,
            languageId = languageId,
            prefix = boundedPrefix,
            suffix = boundedSuffix,
            crossFileSnippets = rankedSnippets
        )
    }

    fun formatFimPrompt(context: CompletionContext): String {
        val sb = StringBuilder()
        for (item in context.crossFileSnippets) {
            sb.append("<|file_sep|>").append(item.path).append('\n')
            sb.append(item.snippet.trimEnd()).append("\n\n")
        }
        sb.append("<|file_sep|>").append(context.filePath).append('\n')
        sb.append("<|fim_prefix|>").append(context.prefix)
        sb.append("<|fim_suffix|>").append(context.suffix)
        sb.append("<|fim_middle|>")
        return sb.toString()
    }

    internal fun extractIdentifiers(text: String): Set<String> =
        identifierRegex.findAll(text)
            .map { it.value }
            .filter { it.lowercase() !in stopWords }
            .toSet()

    private fun jaccardScore(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val intersection = a.count { it in b }
        if (intersection == 0) return 0.0
        val union = a.size + b.size - intersection
        return intersection.toDouble() / union.toDouble()
    }

    private fun preserveHeaderAndTail(rawPrefix: String, maxChars: Int): String {
        if (rawPrefix.length <= maxChars) return rawPrefix
        if (maxChars <= 0) return ""

        val lines = rawPrefix.lines()
        val headerLines = mutableListOf<String>()
        var headerChars = 0
        val headerBudget = (maxChars * 0.25).toInt()
        for (line in lines) {
            val trimmed = line.trimStart()
            val isHeader = trimmed.startsWith("package ") ||
                trimmed.startsWith("import ") ||
                trimmed.startsWith("from ") ||
                trimmed.startsWith("#include") ||
                trimmed.startsWith("using ")
            if (!isHeader && headerLines.isNotEmpty()) break
            if (!isHeader && trimmed.isNotEmpty()) break
            if (headerChars + line.length + 1 > headerBudget) break
            headerLines.add(line)
            headerChars += line.length + 1
        }

        val header = if (headerLines.isEmpty()) "" else headerLines.joinToString("\n") + "\n// ...\n"
        val tailBudget = (maxChars - header.length).coerceAtLeast(min(200, maxChars))
        val tail = rawPrefix.takeLast(tailBudget)
        val firstNewline = tail.indexOf('\n')
        val cleanTail = if (firstNewline > 0 && tail.length - firstNewline > 40) {
            tail.substring(firstNewline + 1)
        } else {
            tail
        }
        return if (header.length + cleanTail.length <= maxChars) {
            header + cleanTail
        } else {
            rawPrefix.takeLast(maxChars)
        }
    }

    private fun extractRelevantSlice(content: String, queryIdentifiers: Set<String>, maxChars: Int): String {
        if (content.length <= maxChars) return content
        val lines = content.lines()
        if (queryIdentifiers.isEmpty()) return content.take(maxChars)

        val matchedIndices = lines.indices.filter { idx ->
            val line = lines[idx]
            queryIdentifiers.any { id -> line.contains(id) }
        }
        if (matchedIndices.isEmpty()) return content.take(maxChars)

        val center = matchedIndices.first()
        val start = (center - 4).coerceAtLeast(0)
        val sb = StringBuilder()
        for (i in start until lines.size) {
            val next = lines[i] + "\n"
            if (sb.length + next.length > maxChars) break
            sb.append(next)
        }
        return sb.toString().ifBlank { content.take(maxChars) }
    }
}
