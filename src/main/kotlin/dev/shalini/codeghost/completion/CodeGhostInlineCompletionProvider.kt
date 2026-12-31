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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class CodeGhostInlineCompletionProvider : DebouncedInlineCompletionProvider() {

    override val id: InlineCompletionProviderID
        get() = InlineCompletionProviderID("dev.shalini.codeghost")

    override suspend fun getDebounceDelay(request: InlineCompletionRequest): Duration =
        CodeGhostSettings.getInstance().effectiveState().debounceMs.milliseconds

    override fun isEnabled(event: InlineCompletionEvent): Boolean {
        val settings = CodeGhostSettings.getInstance().effectiveState()
        if (!settings.enabled) return false
        val document = event.toRequest()?.document ?: return false
        return document.isWritable && document.textLength <= CodeGhostSettings.Bounds.MAX_DOCUMENT_CHARS
    }

    override suspend fun getSuggestionDebounced(request: InlineCompletionRequest): InlineCompletionSuggestion {
        val settingsFacade = CodeGhostSettings.getInstance()
        val settings = settingsFacade.effectiveState()
        if (!settings.enabled) return InlineCompletionSuggestion.Empty

        val project = request.editor.project ?: return InlineCompletionSuggestion.Empty
        val telemetry = project.service<CodeGhostTelemetryService>()
        val cache = CompletionCache.getInstance()
        val client = CompletionClient.getInstance()

        val context = readAction {
            extractContext(request, project, settings)
        }
        val contextPaths = context.crossFileSnippets.map { it.path }

        cache.get(
            filePath = context.filePath,
            languageId = context.languageId,
            prefix = context.prefix,
            suffix = context.suffix,
            providerMode = settings.providerMode,
            modelName = settings.modelName,
            singleLineMode = settings.singleLineMode
        )?.let { hit ->
            telemetry.recordCacheHit(hit.speculativeMatch, contextPaths, hit.completion, latencyMs = 1L)
            return singleGraySuggestion(hit.completion)
        }

        val apiKey = settingsFacade.getApiKey()
        val requiresKey = settings.providerMode == CodeGhostSettings.PROVIDER_OPENAI_COMPATIBLE ||
            settings.providerMode == CodeGhostSettings.PROVIDER_RAW_FIM
        if (requiresKey && apiKey.isBlank()) {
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
                cache.put(
                    filePath = context.filePath,
                    languageId = context.languageId,
                    prefix = context.prefix,
                    suffix = context.suffix,
                    completion = cleaned,
                    providerMode = settings.providerMode,
                    modelName = settings.modelName,
                    singleLineMode = settings.singleLineMode
                )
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
