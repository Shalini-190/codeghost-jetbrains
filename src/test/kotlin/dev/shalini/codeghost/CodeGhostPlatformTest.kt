package dev.shalini.codeghost

import com.intellij.codeInsight.inline.completion.InlineCompletionProvider
import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.shalini.codeghost.cache.CompletionCache
import dev.shalini.codeghost.client.CompletionClient
import dev.shalini.codeghost.completion.CodeGhostInlineCompletionProvider
import dev.shalini.codeghost.settings.CodeGhostSettings
import dev.shalini.codeghost.telemetry.CodeGhostTelemetryService

class CodeGhostPlatformTest : BasePlatformTestCase() {

    fun testProviderAndAppServicesRegisteredInPlatform() {
        val providers = InlineCompletionProvider.extensions()
        assertTrue(
            "Expected CodeGhostInlineCompletionProvider to be registered",
            providers.any { it is CodeGhostInlineCompletionProvider }
        )
        assertNotNull(CompletionCache.getInstance())
        assertNotNull(CompletionClient.getInstance())
    }

    fun testSettingsEnvOverridesAndBoundsClamping() {
        val settings = CodeGhostSettings.getInstance()
        settings.state.debounceMs = 5
        val resolved = settings.effectiveState { key ->
            when (key) {
                "CODEGHOST_API_BASE" -> "https://custom.endpoint/v1"
                "CODEGHOST_MODEL" -> "custom-coder-7b"
                "CODEGHOST_PROVIDER" -> CodeGhostSettings.PROVIDER_RAW_FIM
                "CODEGHOST_API_KEY" -> "env-secret"
                else -> null
            }
        }
        assertEquals(CodeGhostSettings.Bounds.MIN_DEBOUNCE_MS, resolved.debounceMs)
        assertEquals("https://custom.endpoint/v1", resolved.apiBaseUrl)
        assertEquals("custom-coder-7b", resolved.modelName)
        assertEquals(CodeGhostSettings.PROVIDER_RAW_FIM, resolved.providerMode)
    }

    fun testTelemetryServiceTracksCacheAndSpeculativeStats() {
        val telemetry = project.service<CodeGhostTelemetryService>()
        telemetry.reset()
        telemetry.recordCacheHit(speculative = true, contextFiles = listOf("Helper.kt"), suggestion = "foo()", latencyMs = 1L)
        val snap = telemetry.snapshot()
        assertEquals(1, snap.totalRequests)
        assertEquals(1, snap.cacheHits)
        assertEquals(1, snap.speculativeHits)
        assertEquals(listOf("Helper.kt"), snap.lastContextFiles)
    }
}
