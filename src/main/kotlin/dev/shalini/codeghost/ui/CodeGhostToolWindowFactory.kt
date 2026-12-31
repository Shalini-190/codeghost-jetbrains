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
import dev.shalini.codeghost.client.CompletionClient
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

    private class CodeGhostToolWindowPanel(private val project: Project) : JBPanel<CodeGhostToolWindowPanel>(BorderLayout(8, 8)) {
        private val telemetry = project.service<CodeGhostTelemetryService>()
        private val statusLabel = JBLabel()
        private val statsLabel = JBLabel()
        private val contextLabel = JBLabel()
        private val previewLabel = JBLabel()
        private val errorLabel = JBLabel()

        init {
            border = BorderFactory.createEmptyBorder(10, 10, 10, 10)
            val infoGrid = JBPanel<JBPanel<*>>(GridLayout(0, 1, 4, 4)).apply {
                add(statusLabel)
                add(statsLabel)
                add(contextLabel)
                add(previewLabel)
                add(errorLabel)
            }

            val buttonRow = JBPanel<JBPanel<*>>(GridLayout(1, 3, 6, 0)).apply {
                add(JButton("Test Endpoint").apply {
                    addActionListener { runEndpointProbe() }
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
            val state = CodeGhostSettings.getInstance().state
            val snap = telemetry.snapshot()
            statusLabel.text = "<html><b>Engine:</b> ${state.providerMode} (${state.modelName}) · Enabled: ${state.enabled}</html>"
            statsLabel.text =
                "<html><b>Requests:</b> ${snap.totalRequests} · <b>Cache Hits:</b> ${snap.cacheHits} " +
                    "(Speculative: ${snap.speculativeHits}) · <b>Avg Latency:</b> ${snap.avgLatencyMs} ms</html>"
            val ctx = if (snap.lastContextFiles.isEmpty()) "none" else snap.lastContextFiles.joinToString(", ")
            contextLabel.text = "<html><b>Last Source:</b> ${snap.lastSource} · <b>Cross-File Context:</b> $ctx</html>"
            previewLabel.text = "<html><b>Last Ghost Text:</b> <code>${snap.lastSuggestionPreview}</code></html>"
            errorLabel.text = snap.lastError?.let { "<html><b>Status Note:</b> $it</html>" } ?: "<html><b>Status:</b> Healthy</html>"
        }

        private fun runEndpointProbe() {
            val settings = CodeGhostSettings.getInstance().state
            val apiKey = CodeGhostSettings.getInstance().getApiKey()
            ApplicationManager.getApplication().executeOnPooledThread {
                val sampleCtx = ContextBuilder.build(
                    filePath = "Probe.kt",
                    languageId = "kotlin",
                    documentText = "fun add(a: Int, b: Int): Int {\n    return ",
                    caretOffset = 38
                )
                runCatching {
                    runBlocking {
                        CompletionClient().complete(sampleCtx, settings, apiKey)
                    }
                }.onSuccess { resp ->
                    telemetry.recordApiCompletion(resp.source, emptyList(), resp.text, resp.latencyMs)
                }.onFailure { err ->
                    telemetry.recordError(err.message ?: "Probe failed")
                }
            }
        }
    }
}
