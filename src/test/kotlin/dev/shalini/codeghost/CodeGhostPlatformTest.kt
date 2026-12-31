package dev.shalini.codeghost

import com.intellij.codeInsight.inline.completion.InlineCompletionProvider
import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.shalini.codeghost.completion.CodeGhostInlineCompletionProvider
import dev.shalini.codeghost.settings.CodeGhostSettings
import dev.shalini.codeghost.telemetry.CodeGhostTelemetryService

class CodeGhostPlatformTest : BasePlatformTestCase() {

    fun testProviderExtensionRegisteredInPlatform() {
        val providers = InlineCompletionProvider.extensions()
        assertTrue(
            "Expected CodeGhostInlineCompletionProvider to be registered",
            providers.any { it is CodeGhostInlineCompletionProvider }
        )
    }

    fun testSettingsAndTelemetryServicesInitializeCleanly() {
        val settings = CodeGhostSettings.getInstance()
        assertNotNull(settings.state)
        assertTrue(settings.state.debounceMs in 40..1500)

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
