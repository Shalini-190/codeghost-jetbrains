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
        var apiBaseUrl: String = "https://api.groq.com/openai/v1",
        var modelName: String = "llama-3.3-70b-versatile",
        var pythonProxyUrl: String = "http://127.0.0.1:8787",
        var debounceMs: Int = 180,
        var maxTokens: Int = 160,
        var maxPrefixChars: Int = 3500,
        var maxSuffixChars: Int = 1200,
        var maxCrossFileSnippets: Int = 3,
        var singleLineMode: Boolean = false
    )

    private var myState = State()

    override fun getState(): State = myState

    override fun loadState(state: State) {
        myState = state
    }

    fun getApiKey(): String {
        val safeValue = runCatching {
            PasswordSafe.instance.getPassword(credentialAttributes())
        }.getOrNull().orEmpty().trim()
        if (safeValue.isNotEmpty()) return safeValue

        for (envName in listOf("CODEGHOST_API_KEY", "GROQ_API_KEY", "OPENAI_API_KEY")) {
            val envVal = System.getenv(envName)?.trim().orEmpty()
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

    companion object {
        const val PROVIDER_OPENAI_COMPATIBLE = "openai_compatible"
        const val PROVIDER_PYTHON_PROXY = "python_proxy"
        const val PROVIDER_OLLAMA_FIM = "ollama_fim"

        fun getInstance(): CodeGhostSettings =
            ApplicationManager.getApplication().getService(CodeGhostSettings::class.java)
    }
}
