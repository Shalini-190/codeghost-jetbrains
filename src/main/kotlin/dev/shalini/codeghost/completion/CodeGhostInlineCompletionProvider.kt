package dev.shalini.codeghost.completion

import com.intellij.codeInsight.inline.completion.DebouncedInlineCompletionProvider
import com.intellij.codeInsight.inline.completion.InlineCompletionEvent
import com.intellij.codeInsight.inline.completion.InlineCompletionProviderID
import com.intellij.codeInsight.inline.completion.InlineCompletionRequest
import com.intellij.codeInsight.inline.completion.elements.InlineCompletionGrayTextElement
import com.intellij.codeInsight.inline.completion.suggestion.InlineCompletionSingleSuggestion
import com.intellij.codeInsight.inline.completion.suggestion.InlineCompletionSuggestion
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import dev.shalini.codeghost.cache.CompletionCache
import dev.shalini.codeghost.client.CompletionClient
import dev.shalini.codeghost.context.CompletionContext
import dev.shalini.codeghost.context.ContextBuilder
import dev.shalini.codeghost.context.CrossFileCandidate
import dev.shalini.codeghost.settings.CodeGhostSettings
import dev.shalini.codeghost.telemetry.CodeGhostTelemetryService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class CodeGhostInlineCompletionProvider : DebouncedInlineCompletionProvider() {

    private val client = CompletionClient()
    private val cache = CompletionCache(maxEntries = 256)

    override val id: InlineCompletionProviderID
        get() = InlineCompletionProviderID("dev.shalini.codeghost")

    override suspend fun getDebounceDelay(request: InlineCompletionRequest): Duration =
        CodeGhostSettings.getInstance().state.debounceMs.coerceIn(40, 1500).milliseconds

    override fun isEnabled(event: InlineCompletionEvent): Boolean {
        val settings = CodeGhostSettings.getInstance().state
        if (!settings.enabled) return false
        val document = event.toRequest()?.document ?: return false
        return document.isWritable && document.textLength <= 400_000
    }

    override suspend fun getSuggestionDebounced(request: InlineCompletionRequest): InlineCompletionSuggestion {
        val settings = CodeGhostSettings.getInstance().state
        if (!settings.enabled) return InlineCompletionSuggestion.Empty

        val project = request.editor.project ?: return InlineCompletionSuggestion.Empty
        val telemetry = project.service<CodeGhostTelemetryService>()

        val context = readAction {
            extractContext(request, project, settings)
        }

        val contextPaths = context.crossFileSnippets.map { it.path }

        // Serve exact or speculative prefix-continuation cache hits immediately (<1ms).
        cache.get(context.filePath, context.languageId, context.prefix, context.suffix)?.let { hit ->
            telemetry.recordCacheHit(hit.speculativeMatch, contextPaths, hit.completion, latencyMs = 1L)
            return singleGraySuggestion(hit.completion)
        }

        val apiKey = CodeGhostSettings.getInstance().getApiKey()
        if (settings.providerMode == CodeGhostSettings.PROVIDER_OPENAI_COMPATIBLE && apiKey.isBlank()) {
            telemetry.recordError("No API key set (configure in Tools -> CodeGhost Autocomplete or CODEGHOST_API_KEY env).")
            return InlineCompletionSuggestion.Empty
        }

        return try {
            val response = client.complete(context, settings, apiKey)
            val cleaned = SuggestionSanitizer.sanitize(
                rawSuggestion = response.text,
                prefix = context.prefix,
                suffix = context.suffix,
                singleLineOnly = settings.singleLineMode
            )
            if (cleaned.isEmpty()) {
                InlineCompletionSuggestion.Empty
            } else {
                cache.put(context.filePath, context.languageId, context.prefix, context.suffix, cleaned)
                telemetry.recordApiCompletion(response.source, contextPaths, cleaned, response.latencyMs)
                singleGraySuggestion(cleaned)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            thisLogger().debug("CodeGhost completion error: ${t.message}", t)
            telemetry.recordError(t.message ?: t.javaClass.simpleName)
            InlineCompletionSuggestion.Empty
        }
    }

    internal fun clearCache() {
        cache.clear()
    }

    private fun singleGraySuggestion(text: String): InlineCompletionSuggestion =
        InlineCompletionSingleSuggestion.build {
            emit(InlineCompletionGrayTextElement(text))
        }

    private fun extractContext(
        request: InlineCompletionRequest,
        project: Project,
        settings: CodeGhostSettings.State
    ): CompletionContext {
        val document = request.document
        val file = request.file
        val caretOffset = request.endOffset.coerceIn(0, document.textLength)
        val filePath = file.virtualFile?.path ?: file.name
        val languageId = file.language.id.lowercase()

        val editorManager = FileEditorManager.getInstance(project)
        val docManager = FileDocumentManager.getInstance()
        val openFiles = editorManager.openFiles
            .asSequence()
            .filter { it.isValid && !it.isDirectory && it.path != filePath }
            .take(12)
            .mapIndexedNotNull { idx, vf ->
                val docText = docManager.getDocument(vf)?.text ?: return@mapIndexedNotNull null
                CrossFileCandidate(path = vf.name, content = docText, recencyRank = idx)
            }
            .toList()

        return ContextBuilder.build(
            filePath = filePath,
            languageId = languageId,
            documentText = document.text,
            caretOffset = caretOffset,
            openFiles = openFiles,
            maxPrefixChars = settings.maxPrefixChars,
            maxSuffixChars = settings.maxSuffixChars,
            maxCrossFileSnippets = settings.maxCrossFileSnippets
        )
    }
}
