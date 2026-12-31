package dev.shalini.codeghost.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.content.ContentFactory
import dev.shalini.codeghost.cache.CompletionCache
import dev.shalini.codeghost.client.CompletionClient
import dev.shalini.codeghost.completion.SuggestionSanitizer
import dev.shalini.codeghost.context.ContextBuilder
import dev.shalini.codeghost.settings.CodeGhostConfigurable
import dev.shalini.codeghost.settings.CodeGhostSettings
import dev.shalini.codeghost.telemetry.CodeGhostTelemetryService
import kotlinx.coroutines.runBlocking
import java.awt.BorderLayout
import java.awt.GridLayout
import javax.swing.BorderFactory
import javax.swing.JButton

class CodeGhostToolWindowFactory : ToolWindowFactory {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = CodeGhostToolWindowPanel(project)
        val content = ContentFactory.getInstance().createContent(panel, "Telemetry", false)
        toolWindow.contentManager.addContent(content)
    }

    override fun shouldBeAvailable(project: Project): Boolean = true

    private class CodeGhostToolWindowPanel(private val project: Project) :
        JBPanel<CodeGhostToolWindowPanel>(BorderLayout(8, 8)) {

        private val telemetry = project.service<CodeGhostTelemetryService>()
        private val statusLabel = JBLabel()
        private val statsLabel = JBLabel()
        private val contextLabel = JBLabel()
        private val previewLabel = JBLabel()
        private val errorLabel = JBLabel()
        private val testButton = JButton("Test Endpoint")

        init {
            border = BorderFactory.createEmptyBorder(10, 10, 10, 10)
            val infoGrid = JBPanel<JBPanel<*>>(GridLayout(0, 1, 4, 4)).apply {
                add(statusLabel)
                add(statsLabel)
                add(contextLabel)
                add(previewLabel)
                add(errorLabel)
            }

            testButton.addActionListener { runEndpointProbe() }
            val buttonRow = JBPanel<JBPanel<*>>(GridLayout(1, 4, 6, 0)).apply {
                add(testButton)
                add(JButton("Clear Cache").apply {
                    addActionListener {
                        CompletionCache.getInstance().clear()
                        refresh()
                    }
                })
                add(JButton("Settings").apply {
                    addActionListener {
                        ShowSettingsUtil.getInstance().showSettingsDialog(project, CodeGhostConfigurable::class.java)
                        refresh()
                    }
                })
                add(JButton("Reset Stats").apply {
                    addActionListener { telemetry.reset() }
                })
            }

            add(infoGrid, BorderLayout.NORTH)
            add(buttonRow, BorderLayout.SOUTH)

            telemetry.addListener {
                ApplicationManager.getApplication().invokeLater { refresh() }
            }
            refresh()
        }

        private fun refresh() {
            val state = CodeGhostSettings.getInstance().effectiveState()
            val snap = telemetry.snapshot()
            val cacheSize = CompletionCache.getInstance().size()

            statusLabel.text = "<html><b>Engine:</b> ${escapeHtml(state.providerMode)} " +
                "(${escapeHtml(state.modelName)}) · Enabled: ${state.enabled}</html>"
            statsLabel.text =
                "<html><b>Requests:</b> ${snap.totalRequests} · <b>Cache Hits:</b> ${snap.cacheHits} " +
                    "(Speculative: ${snap.speculativeHits}) · <b>Cached Entries:</b> $cacheSize · " +
                    "<b>Avg Latency:</b> ${snap.avgLatencyMs} ms</html>"
            val ctx = if (snap.lastContextFiles.isEmpty()) "none" else snap.lastContextFiles.joinToString(", ")
            contextLabel.text = "<html><b>Last Source:</b> ${escapeHtml(snap.lastSource)} · " +
                "<b>Cross-File Context:</b> ${escapeHtml(ctx)}</html>"
            previewLabel.text = "<html><b>Last Ghost Text:</b> <code>${escapeHtml(snap.lastSuggestionPreview)}</code></html>"
            errorLabel.text = snap.lastError?.let {
                "<html><b>Status Note:</b> ${escapeHtml(it)}</html>"
            } ?: "<html><b>Status:</b> Healthy</html>"
        }

        private fun runEndpointProbe() {
            val settingsFacade = CodeGhostSettings.getInstance()
            val settings = settingsFacade.effectiveState()
            val apiKey = settingsFacade.getApiKey()
            testButton.isEnabled = false
            ApplicationManager.getApplication().executeOnPooledThread {
                val sampleCtx = ContextBuilder.build(
                    filePath = "Probe.kt",
                    languageId = "kotlin",
                    documentText = "fun add(a: Int, b: Int): Int {\n    return ",
                    caretOffset = 38
                )
                try {
                    val resp = runBlocking {
                        CompletionClient.getInstance().complete(sampleCtx, settings, apiKey)
                    }
                    val cleaned = SuggestionSanitizer.sanitize(resp.text, sampleCtx.prefix, sampleCtx.suffix)
                    telemetry.recordApiCompletion(resp.source, emptyList(), cleaned.ifEmpty { resp.text }, resp.latencyMs)
                } catch (t: Throwable) {
                    telemetry.recordError(t.message ?: "Probe failed")
                } finally {
                    ApplicationManager.getApplication().invokeLater {
                        testButton.isEnabled = true
                        refresh()
                    }
                }
            }
        }
    }

    companion object {
        internal fun escapeHtml(input: String): String = buildString(input.length) {
            for (ch in input) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&#39;")
                    else -> append(ch)
                }
            }
        }
    }
}
