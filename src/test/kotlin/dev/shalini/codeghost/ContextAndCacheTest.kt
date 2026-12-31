package dev.shalini.codeghost

import dev.shalini.codeghost.cache.CompletionCache
import dev.shalini.codeghost.client.CompletionClient
import dev.shalini.codeghost.completion.SuggestionSanitizer
import dev.shalini.codeghost.context.ContextBuilder
import dev.shalini.codeghost.context.CrossFileCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextAndCacheTest {

    @Test
    fun `context builder ranks open file with higher identifier overlap first`() {
        val mainDoc = """
            import com.example.billing.InvoiceCalculator

            fun computeInvoiceTotal(items: List<LineItem>): Double {
                return InvoiceCalculator.
        """.trimIndent()

        val irrelevant = CrossFileCandidate(
            path = "ThemeConfig.kt",
            content = "object ThemeConfig { val darkColor = 0x111111 }",
            recencyRank = 0
        )
        val relevant = CrossFileCandidate(
            path = "InvoiceCalculator.kt",
            content = """
                package com.example.billing
                object InvoiceCalculator {
                    fun sumLineItems(items: List<LineItem>): Double = items.sumOf { it.price }
                }
            """.trimIndent(),
            recencyRank = 3
        )

        val ctx = ContextBuilder.build(
            filePath = "BillingService.kt",
            languageId = "kotlin",
            documentText = mainDoc,
            caretOffset = mainDoc.length,
            openFiles = listOf(irrelevant, relevant),
            maxCrossFileSnippets = 1
        )

        assertEquals(1, ctx.crossFileSnippets.size)
        assertEquals("InvoiceCalculator.kt", ctx.crossFileSnippets.first().path)
        val fimPrompt = ContextBuilder.formatFimPrompt(ctx)
        assertTrue(fimPrompt.contains("<|file_sep|>InvoiceCalculator.kt"))
        assertTrue(fimPrompt.endsWith("<|fim_middle|>"))
    }

    @Test
    fun `context builder preserves imports when truncating long prefix`() {
        val imports = "import java.time.Instant\nimport kotlin.math.max\n\n"
        val filler = "val line = 1\n".repeat(400)
        val doc = imports + filler + "fun nowSeconds(): Long = Instant."

        val ctx = ContextBuilder.build(
            filePath = "Clock.kt",
            languageId = "kotlin",
            documentText = doc,
            caretOffset = doc.length,
            maxPrefixChars = 500
        )

        assertTrue(ctx.prefix.contains("import java.time.Instant"))
        assertTrue(ctx.prefix.endsWith("Instant."))
        assertTrue(ctx.prefix.length <= 500)
    }

    @Test
    fun `sanitizer strips markdown fences echoed prefix and suffix overlap`() {
        val raw = """
            ```kotlin
            return a + b)
            ```
        """.trimIndent()

        val cleaned = SuggestionSanitizer.sanitize(
            rawSuggestion = raw,
            prefix = "fun sum(a: Int, b: Int) = ",
            suffix = ")\n}"
        )

        assertEquals("return a + b", cleaned)
    }

    @Test
    fun `sanitizer respects single line mode`() {
        val raw = "sumOf { it.amount }\n}\nfun extra() = 1"
        val cleaned = SuggestionSanitizer.sanitize(
            rawSuggestion = raw,
            prefix = "items.",
            suffix = "",
            singleLineOnly = true
        )
        assertEquals("sumOf { it.amount }", cleaned)
    }

    @Test
    fun `cache supports exact hit and speculative prefix continuation`() {
        val cache = CompletionCache(maxEntries = 4)
        cache.put(
            filePath = "App.kt",
            languageId = "kotlin",
            prefix = "val total = items.",
            suffix = "\n}",
            completion = "sumOf { it.price }"
        )

        val exact = cache.get("App.kt", "kotlin", "val total = items.", "\n}")
        assertNotNull(exact)
        assertFalse(exact!!.speculativeMatch)
        assertEquals("sumOf { it.price }", exact.completion)

        val continued = cache.get("App.kt", "kotlin", "val total = items.sumOf { ", "\n}")
        assertNotNull(continued)
        assertTrue(continued!!.speculativeMatch)
        assertEquals("it.price }", continued.completion)

        val miss = cache.get("App.kt", "kotlin", "val total = items.filter {", "\n}")
        assertNull(miss)
    }

    @Test
    fun `client parses openai chat completion JSON payload`() {
        val json = """
            {
              "id": "chatcmpl-123",
              "choices": [
                {
                  "index": 0,
                  "message": { "role": "assistant", "content": "a + b" }
                }
              ]
            }
        """.trimIndent()
        val parsed = CompletionClient().parseOpenAiContent(json)
        assertEquals("a + b", parsed)
    }
}
