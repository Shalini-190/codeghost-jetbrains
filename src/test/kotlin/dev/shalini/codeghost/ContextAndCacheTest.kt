package dev.shalini.codeghost

import com.sun.net.httpserver.HttpServer
import dev.shalini.codeghost.cache.CompletionCache
import dev.shalini.codeghost.client.CompletionClient
import dev.shalini.codeghost.completion.SuggestionSanitizer
import dev.shalini.codeghost.context.ContextBuilder
import dev.shalini.codeghost.context.CrossFileCandidate
import dev.shalini.codeghost.settings.CodeGhostSettings
import dev.shalini.codeghost.ui.CodeGhostToolWindowFactory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

class ContextAndCacheTest {

    @Test
    fun `context builder ranks open file with higher whole-identifier overlap first`() {
        val mainDoc = """
            import com.example.billing.InvoiceCalculator

            fun computeInvoiceTotal(items: List<LineItem>): Double {
                return InvoiceCalculator.
        """.trimIndent()

        val irrelevant = CrossFileCandidate(
            path = "ThemeConfig.kt",
            content = "object ThemeConfig { val summary = 0x111111 }",
            recencyRank = 0
        )
        val relevant = CrossFileCandidate(
            path = "InvoiceCalculator.kt",
            content = """
                package com.example.billing
                // unrelated preamble
                ${"// filler line\n".repeat(30)}
                object InvoiceCalculator {
                    fun computeInvoiceTotal(items: List<LineItem>): Double = items.sumOf { it.price }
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
            maxCrossFileSnippets = 1,
            maxSnippetChars = 260
        )

        assertEquals(1, ctx.crossFileSnippets.size)
        assertEquals("InvoiceCalculator.kt", ctx.crossFileSnippets.first().path)
        assertTrue(ctx.crossFileSnippets.first().snippet.contains("computeInvoiceTotal"))
        val fimPrompt = ContextBuilder.formatFimPrompt(ctx)
        assertTrue(fimPrompt.contains("<|file_sep|>InvoiceCalculator.kt"))
        assertTrue(fimPrompt.endsWith("<|fim_middle|>"))
    }

    @Test
    fun `context builder preserves imports past leading license comment with language-appropriate ellipsis`() {
        val header = "/* Copyright 2026 */\n"
        val imports = "from datetime import datetime\nimport math\n\n"
        val filler = "x = 1\n".repeat(300)
        val doc = header + imports + filler + "def now_ts():\n    return datetime."

        val ctx = ContextBuilder.build(
            filePath = "clock.py",
            languageId = "python",
            documentText = doc,
            caretOffset = doc.length,
            maxPrefixChars = 500
        )

        assertTrue(ctx.prefix.contains("from datetime import datetime"))
        assertTrue(ctx.prefix.contains("# ..."))
        assertFalse(ctx.prefix.contains("// ..."))
        assertTrue(ctx.prefix.endsWith("datetime."))
        assertTrue(ctx.prefix.length <= 500)
    }

    @Test
    fun `sanitizer strips fences, echoed partial tokens, and guards balanced delimiters`() {
        val fenced = "   ```kotlin\nCalculator.sumOf { it.price })\n```"
        assertEquals(
            "ulator.sumOf { it.price }",
            SuggestionSanitizer.sanitize(fenced, "val res = Calc", ")\n}")
        )

        // Closing paren opened by `calculate(` inside suggestion itself must NOT be stripped.
        assertEquals(
            "calculate(a + b)",
            SuggestionSanitizer.sanitize("calculate(a + b)", "print(", ")")
        )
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
    fun `cache supports exact hit, speculative continuation, and model key isolation`() {
        val cache = CompletionCache(maxEntries = 4)
        cache.put(
            filePath = "App.kt",
            languageId = "kotlin",
            prefix = "val total = items.",
            suffix = "\n}",
            completion = "sumOf { it.price }",
            providerMode = CodeGhostSettings.PROVIDER_OPENAI_COMPATIBLE,
            modelName = "model-a"
        )

        val exact = cache.get(
            "App.kt", "kotlin", "val total = items.", "\n}",
            CodeGhostSettings.PROVIDER_OPENAI_COMPATIBLE, "model-a"
        )
        assertNotNull(exact)
        assertFalse(exact!!.speculativeMatch)
        assertEquals("sumOf { it.price }", exact.completion)

        val continued = cache.get(
            "App.kt", "kotlin", "val total = items.sumOf { ", "\n}",
            CodeGhostSettings.PROVIDER_OPENAI_COMPATIBLE, "model-a"
        )
        assertNotNull(continued)
        assertTrue(continued!!.speculativeMatch)
        assertEquals("it.price }", continued.completion)

        val wrongModel = cache.get(
            "App.kt", "kotlin", "val total = items.", "\n}",
            CodeGhostSettings.PROVIDER_OPENAI_COMPATIBLE, "model-b"
        )
        assertNull(wrongModel)
    }

    @Test
    fun `completion client executes live loopback HTTP across openai, raw fim, and python proxy modes`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { ex ->
            val body = """{"choices":[{"message":{"content":"a + b"}}]}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v1/fim/completions") { ex ->
            val body = """{"choices":[{"text":"x * 2"}]}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v1/complete") { ex ->
            val body = """{"completion":"result","backend_used":"offline_heuristic"}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()

        val port = server.address.port
        val client = CompletionClient()
        try {
            val ctx = ContextBuilder.build("App.kt", "kotlin", "fun f() = ", 10)

            val chatResp = runBlocking {
                client.complete(
                    ctx,
                    CodeGhostSettings.State(
                        providerMode = CodeGhostSettings.PROVIDER_OPENAI_COMPATIBLE,
                        apiBaseUrl = "http://127.0.0.1:$port/v1",
                        modelName = "test-chat"
                    ),
                    "test-key"
                )
            }
            assertEquals("a + b", chatResp.text)
            assertEquals("openai:test-chat", chatResp.source)

            val fimResp = runBlocking {
                client.complete(
                    ctx,
                    CodeGhostSettings.State(
                        providerMode = CodeGhostSettings.PROVIDER_RAW_FIM,
                        apiBaseUrl = "http://127.0.0.1:$port/v1",
                        modelName = "test-fim"
                    ),
                    "test-key"
                )
            }
            assertEquals("x * 2", fimResp.text)
            assertEquals("fim:test-fim", fimResp.source)

            val proxyResp = runBlocking {
                client.complete(
                    ctx,
                    CodeGhostSettings.State(
                        providerMode = CodeGhostSettings.PROVIDER_PYTHON_PROXY,
                        pythonProxyUrl = "http://127.0.0.1:$port"
                    ),
                    ""
                )
            }
            assertEquals("result", proxyResp.text)
            assertEquals("offline_heuristic", proxyResp.source)
        } finally {
            client.dispose()
            server.stop(0)
        }
    }

    @Test
    fun `html escaping neutralizes angle brackets in telemetry labels`() {
        val escaped = CodeGhostToolWindowFactory.escapeHtml("List<String> & \"x\"")
        assertEquals("List&lt;String&gt; &amp; &quot;x&quot;", escaped)
    }
}
