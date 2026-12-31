package dev.shalini.codeghost.settings

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage

@Service(Service.Level.APP)
@State(
    name = "dev.shalini.codeghost.settings.CodeGhostSettings",
    storages = [Storage("CodeGhostSettings.xml")]
)
class CodeGhostSettings : PersistentStateComponent<CodeGhostSettings.State> {

    data class State(
        var enabled: Boolean = true,
        var providerMode: String = PROVIDER_OPENAI_COMPATIBLE,
        var apiBaseUrl: String = Defaults.API_BASE_URL,
        var modelName: String = Defaults.MODEL_NAME,
        var pythonProxyUrl: String = Defaults.PYTHON_PROXY_URL,
        var debounceMs: Int = Defaults.DEBOUNCE_MS,
        var maxTokens: Int = Defaults.MAX_TOKENS,
        var maxPrefixChars: Int = Defaults.MAX_PREFIX_CHARS,
        var maxSuffixChars: Int = Defaults.MAX_SUFFIX_CHARS,
        var maxCrossFileSnippets: Int = Defaults.MAX_CROSS_FILE_SNIPPETS,
        var requestTimeoutSeconds: Int = Defaults.REQUEST_TIMEOUT_SECONDS,
        var temperature: Double = Defaults.TEMPERATURE,
        var singleLineMode: Boolean = false
    )

    private var myState = State()

    override fun getState(): State = myState

    override fun loadState(state: State) {
        myState = state
    }

    /**
     * Resolves runtime configuration combining persisted IDE state with optional environment overrides
     * (`CODEGHOST_PROVIDER`, `CODEGHOST_API_BASE`, `CODEGHOST_MODEL`, `CODEGHOST_PROXY_URL`).
     */
    fun effectiveState(envLookup: (String) -> String? = System::getenv): State {
        val base = myState
        val envProvider = envLookup("CODEGHOST_PROVIDER")?.trim().orEmpty()
        val envBaseUrl = envLookup("CODEGHOST_API_BASE")?.trim().orEmpty()
        val envModel = envLookup("CODEGHOST_MODEL")?.trim().orEmpty()
        val envProxyUrl = envLookup("CODEGHOST_PROXY_URL")?.trim().orEmpty()

        return base.copy(
            providerMode = if (envProvider in SUPPORTED_PROVIDERS) envProvider else base.providerMode,
            apiBaseUrl = envBaseUrl.ifEmpty { base.apiBaseUrl },
            modelName = envModel.ifEmpty { base.modelName },
            pythonProxyUrl = envProxyUrl.ifEmpty { base.pythonProxyUrl },
            debounceMs = base.debounceMs.coerceIn(Bounds.MIN_DEBOUNCE_MS, Bounds.MAX_DEBOUNCE_MS),
            maxTokens = base.maxTokens.coerceIn(Bounds.MIN_TOKENS, Bounds.MAX_TOKENS),
            maxPrefixChars = base.maxPrefixChars.coerceIn(Bounds.MIN_PREFIX_CHARS, Bounds.MAX_PREFIX_CHARS),
            maxSuffixChars = base.maxSuffixChars.coerceIn(Bounds.MIN_SUFFIX_CHARS, Bounds.MAX_SUFFIX_CHARS),
            maxCrossFileSnippets = base.maxCrossFileSnippets.coerceIn(0, Bounds.MAX_CROSS_FILE_SNIPPETS),
            requestTimeoutSeconds = base.requestTimeoutSeconds.coerceIn(Bounds.MIN_TIMEOUT_SEC, Bounds.MAX_TIMEOUT_SEC),
            temperature = base.temperature.coerceIn(0.0, 1.0)
        )
    }

    fun getApiKey(envLookup: (String) -> String? = System::getenv): String {
        val safeValue = runCatching {
            PasswordSafe.instance.getPassword(credentialAttributes())
        }.getOrNull().orEmpty().trim()
        if (safeValue.isNotEmpty()) return safeValue

        for (envName in API_KEY_ENV_VARS) {
            val envVal = envLookup(envName)?.trim().orEmpty()
            if (envVal.isNotEmpty()) return envVal
        }
        return ""
    }

    fun setApiKey(apiKey: String) {
        val trimmed = apiKey.trim()
        runCatching {
            val credentials = if (trimmed.isEmpty()) null else Credentials("codeghost", trimmed)
            PasswordSafe.instance.set(credentialAttributes(), credentials)
        }
    }

    private fun credentialAttributes(): CredentialAttributes =
        CredentialAttributes(generateServiceName("CodeGhost", "api_key"))

    object Defaults {
        const val API_BASE_URL = "https://api.groq.com/openai/v1"
        const val MODEL_NAME = "llama-3.3-70b-versatile"
        const val PYTHON_PROXY_URL = "http://127.0.0.1:8787"
        const val DEBOUNCE_MS = 180
        const val MAX_TOKENS = 160
        const val MAX_PREFIX_CHARS = 3500
        const val MAX_SUFFIX_CHARS = 1200
        const val MAX_CROSS_FILE_SNIPPETS = 3
        const val REQUEST_TIMEOUT_SECONDS = 12
        const val TEMPERATURE = 0.1
    }

    object Bounds {
        const val MIN_DEBOUNCE_MS = 40
        const val MAX_DEBOUNCE_MS = 1500
        const val MIN_TOKENS = 16
        const val MAX_TOKENS = 512
        const val MIN_PREFIX_CHARS = 400
        const val MAX_PREFIX_CHARS = 12000
        const val MIN_SUFFIX_CHARS = 100
        const val MAX_SUFFIX_CHARS = 4000
        const val MAX_CROSS_FILE_SNIPPETS = 6
        const val MIN_TIMEOUT_SEC = 2
        const val MAX_TIMEOUT_SEC = 60
        const val MAX_DOCUMENT_CHARS = 400_000
    }

    companion object {
        const val PROVIDER_OPENAI_COMPATIBLE = "openai_compatible"
        const val PROVIDER_RAW_FIM = "raw_fim"
        const val PROVIDER_PYTHON_PROXY = "python_proxy"
        const val PROVIDER_OLLAMA_FIM = "ollama_fim"

        val SUPPORTED_PROVIDERS = listOf(
            PROVIDER_OPENAI_COMPATIBLE,
            PROVIDER_RAW_FIM,
            PROVIDER_PYTHON_PROXY,
            PROVIDER_OLLAMA_FIM
        )

        private val API_KEY_ENV_VARS = listOf("CODEGHOST_API_KEY", "GROQ_API_KEY", "OPENAI_API_KEY")

        fun getInstance(): CodeGhostSettings =
            ApplicationManager.getApplication().getService(CodeGhostSettings::class.java)
    }
}
