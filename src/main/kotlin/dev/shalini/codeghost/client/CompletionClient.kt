package dev.shalini.codeghost.client

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import dev.shalini.codeghost.context.CompletionContext
import dev.shalini.codeghost.context.ContextBuilder
import dev.shalini.codeghost.settings.CodeGhostSettings
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class CompletionResponse(
    val text: String,
    val source: String,
    val latencyMs: Long
)

@Service(Service.Level.APP)
class CompletionClient(
    customHttpClient: HttpClient? = null
) : Disposable {

    @Suppress("unused")
    constructor() : this(null)

    private val executor = if (customHttpClient == null) {
        Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "codeghost-http").apply { isDaemon = true }
        }
    } else null

    private val httpClient: HttpClient = customHttpClient ?: HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(4))
        .executor(executor)
        .build()

    private val gson = Gson()

    suspend fun complete(
        context: CompletionContext,
        settings: CodeGhostSettings.State,
        apiKey: String
    ): CompletionResponse {
        val started = System.nanoTime()
        return when (settings.providerMode) {
            CodeGhostSettings.PROVIDER_OLLAMA_FIM -> callOllamaFim(context, settings, started)
            CodeGhostSettings.PROVIDER_RAW_FIM -> callRawFim(context, settings, apiKey, started)
            CodeGhostSettings.PROVIDER_PYTHON_PROXY -> callPythonProxy(context, settings, apiKey, started)
            else -> callOpenAiCompatible(context, settings, apiKey, started)
        }
    }

    private suspend fun callOpenAiCompatible(
        context: CompletionContext,
        settings: CodeGhostSettings.State,
        apiKey: String,
        startedNs: Long
    ): CompletionResponse {
        val base = settings.apiBaseUrl.trimEnd('/')
        if (base.isBlank()) {
            throw IllegalStateException("API base URL is empty in CodeGhost settings.")
        }
        val endpoint = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"

        val fimBlock = ContextBuilder.formatFimPrompt(context)
        val systemMsg = JsonObject().apply {
            addProperty("role", "system")
            addProperty(
                "content",
                "You are an ultra-concise IDE inline code completion engine for ${context.languageId}. " +
                    "Output ONLY the exact code that should be inserted between <|fim_prefix|> and <|fim_suffix|>. " +
                    "Never include markdown code fences, backticks, or explanations. Do not repeat prefix or suffix code."
            )
        }
        val userMsg = JsonObject().apply {
            addProperty("role", "user")
            addProperty("content", fimBlock)
        }
        val payload = JsonObject().apply {
            addProperty("model", settings.modelName)
            add("messages", JsonArray().apply { add(systemMsg); add(userMsg) })
            addProperty("temperature", settings.temperature)
            addProperty("max_tokens", settings.maxTokens)
            add("stop", JsonArray().apply { add("<|file_sep|>"); add("<|fim_suffix|>"); add("\n\n\n") })
        }

        val reqBuilder = HttpRequest.newBuilder()
            .uri(URI.create(endpoint))
            .timeout(Duration.ofSeconds(settings.requestTimeoutSeconds.toLong()))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload)))
        if (apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $apiKey")
        }

        val body = sendAsync(reqBuilder.build())
        val content = parseOpenAiContent(body)
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        return CompletionResponse(content, "openai:${settings.modelName}", elapsedMs)
    }

    private suspend fun callRawFim(
        context: CompletionContext,
        settings: CodeGhostSettings.State,
        apiKey: String,
        startedNs: Long
    ): CompletionResponse {
        val base = settings.apiBaseUrl.trimEnd('/')
        if (base.isBlank()) {
            throw IllegalStateException("API base URL is empty in CodeGhost settings.")
        }
        val endpoint = if (base.endsWith("/completions")) base else "$base/fim/completions"

        val prefixWithContext = buildString {
            for (item in context.crossFileSnippets) {
                append("<|file_sep|>").append(item.path).append('\n')
                append(item.snippet.trimEnd()).append("\n\n")
            }
            append(context.prefix)
        }
        val payload = JsonObject().apply {
            addProperty("model", settings.modelName)
            addProperty("prompt", prefixWithContext)
            addProperty("suffix", context.suffix)
            addProperty("temperature", settings.temperature)
            addProperty("max_tokens", settings.maxTokens)
            add("stop", JsonArray().apply { add("<|file_sep|>"); add("<|fim_suffix|>"); add("\n\n\n") })
        }

        val reqBuilder = HttpRequest.newBuilder()
            .uri(URI.create(endpoint))
            .timeout(Duration.ofSeconds(settings.requestTimeoutSeconds.toLong()))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload)))
        if (apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $apiKey")
        }

        val body = sendAsync(reqBuilder.build())
        val content = parseOpenAiContent(body)
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        return CompletionResponse(content, "fim:${settings.modelName}", elapsedMs)
    }

    private suspend fun callOllamaFim(
        context: CompletionContext,
        settings: CodeGhostSettings.State,
        startedNs: Long
    ): CompletionResponse {
        val base = settings.apiBaseUrl.trimEnd('/')
        if (base.isBlank()) {
            throw IllegalStateException("Ollama base URL is empty in CodeGhost settings.")
        }
        val endpoint = if (base.endsWith("/api/generate")) base else "$base/api/generate"

        val payload = JsonObject().apply {
            addProperty("model", settings.modelName)
            addProperty("prompt", ContextBuilder.formatFimPrompt(context))
            addProperty("raw", true)
            addProperty("stream", false)
            add("options", JsonObject().apply {
                addProperty("temperature", settings.temperature)
                addProperty("num_predict", settings.maxTokens)
            })
        }

        val req = HttpRequest.newBuilder()
            .uri(URI.create(endpoint))
            .timeout(Duration.ofSeconds(settings.requestTimeoutSeconds.toLong()))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload)))
            .build()

        val body = sendAsync(req)
        val json = JsonParser.parseString(body).asJsonObject
        val text = json.get("response")?.asString.orEmpty()
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        return CompletionResponse(text, "ollama:${settings.modelName}", elapsedMs)
    }

    private suspend fun callPythonProxy(
        context: CompletionContext,
        settings: CodeGhostSettings.State,
        apiKey: String,
        startedNs: Long
    ): CompletionResponse {
        val base = settings.pythonProxyUrl.trimEnd('/')
        if (base.isBlank()) {
            throw IllegalStateException("Python proxy URL is empty in CodeGhost settings.")
        }
        val endpoint = if (base.endsWith("/v1/complete")) base else "$base/v1/complete"

        val snippetsArray = JsonArray()
        for (item in context.crossFileSnippets) {
            snippetsArray.add(JsonObject().apply {
                addProperty("path", item.path)
                addProperty("snippet", item.snippet)
                addProperty("relevance_score", item.relevanceScore)
            })
        }

        val payload = JsonObject().apply {
            addProperty("file_path", context.filePath)
            addProperty("language_id", context.languageId)
            addProperty("prefix", context.prefix)
            addProperty("suffix", context.suffix)
            add("cross_file_snippets", snippetsArray)
            addProperty("model", settings.modelName)
            addProperty("max_tokens", settings.maxTokens)
            addProperty("single_line", settings.singleLineMode)
        }

        val reqBuilder = HttpRequest.newBuilder()
            .uri(URI.create(endpoint))
            .timeout(Duration.ofSeconds(settings.requestTimeoutSeconds.toLong()))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload)))
        if (apiKey.isNotBlank()) {
            reqBuilder.header("X-CodeGhost-Api-Key", apiKey)
        }

        val body = sendAsync(reqBuilder.build())
        val json = JsonParser.parseString(body).asJsonObject
        val text = json.get("completion")?.asString.orEmpty()
        val backendUsed = json.get("backend_used")?.asString ?: "python_proxy"
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        return CompletionResponse(text, backendUsed, elapsedMs)
    }

    private suspend fun sendAsync(request: HttpRequest): String =
        suspendCancellableCoroutine { cont ->
            val future = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
            cont.invokeOnCancellation { future.cancel(true) }
            future.whenComplete { response, error ->
                if (error != null) {
                    if (cont.isActive) cont.resumeWithException(error)
                } else if (response.statusCode() !in 200..299) {
                    val snippet = response.body().orEmpty().take(240)
                    if (cont.isActive) {
                        cont.resumeWithException(
                            IllegalStateException("HTTP ${response.statusCode()} from ${request.uri()}: $snippet")
                        )
                    }
                } else {
                    if (cont.isActive) cont.resume(response.body().orEmpty())
                }
            }
        }

    internal fun parseOpenAiContent(jsonBody: String): String {
        val root = JsonParser.parseString(jsonBody).asJsonObject
        val choices = root.getAsJsonArray("choices") ?: return ""
        if (choices.size() == 0) return ""
        val first = choices[0].asJsonObject
        val message = first.getAsJsonObject("message")
        return message?.get("content")?.asString
            ?: first.get("text")?.asString
            ?: ""
    }

    override fun dispose() {
        executor?.shutdownNow()
    }

    companion object {
        fun getInstance(): CompletionClient =
            ApplicationManager.getApplication().getService(CompletionClient::class.java)
    }
}
