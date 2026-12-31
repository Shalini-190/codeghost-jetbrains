package dev.shalini.codeghost.settings

import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import dev.shalini.codeghost.cache.CompletionCache
import javax.swing.JPasswordField

class CodeGhostConfigurable : BoundConfigurable("CodeGhost Autocomplete") {

    private val settings = CodeGhostSettings.getInstance()
    private val apiKeyField = JPasswordField()

    override fun createPanel(): DialogPanel {
        val state = settings.state
        apiKeyField.text = settings.getApiKey()

        return panel {
            group("Completion Engine") {
                row {
                    checkBox("Enable inline ghost-text completions")
                        .bindSelected(state::enabled)
                }
                row("Provider Mode:") {
                    comboBox(CodeGhostSettings.SUPPORTED_PROVIDERS)
                        .bindItem(state::providerMode) {
                            state.providerMode = it ?: CodeGhostSettings.PROVIDER_OPENAI_COMPATIBLE
                        }
                }
                row("API Base URL:") {
                    textField()
                        .bindText(state::apiBaseUrl)
                        .align(AlignX.FILL)
                        .comment("e.g. https://api.groq.com/openai/v1, https://codestral.mistral.ai/v1, or http://localhost:11434")
                }
                row("Model Name:") {
                    textField()
                        .bindText(state::modelName)
                        .align(AlignX.FILL)
                        .comment("e.g. llama-3.3-70b-versatile, codestral-latest, qwen2.5-coder:7b")
                }
                row("Python Proxy URL:") {
                    textField()
                        .bindText(state::pythonProxyUrl)
                        .align(AlignX.FILL)
                        .comment("Used in python_proxy mode (companion AST-context server, default http://127.0.0.1:8787)")
                }
                row("API Key (PasswordSafe):") {
                    cell(apiKeyField)
                        .align(AlignX.FILL)
                        .comment("Stored securely in JetBrains PasswordSafe (or read from CODEGHOST_API_KEY / GROQ_API_KEY)")
                }
            }

            group("Latency & Context Window") {
                row("Debounce (ms):") {
                    intTextField(range = CodeGhostSettings.Bounds.MIN_DEBOUNCE_MS..CodeGhostSettings.Bounds.MAX_DEBOUNCE_MS)
                        .bindIntText(state::debounceMs)
                }
                row("Max Output Tokens:") {
                    intTextField(range = CodeGhostSettings.Bounds.MIN_TOKENS..CodeGhostSettings.Bounds.MAX_TOKENS)
                        .bindIntText(state::maxTokens)
                }
                row("Request Timeout (s):") {
                    intTextField(range = CodeGhostSettings.Bounds.MIN_TIMEOUT_SEC..CodeGhostSettings.Bounds.MAX_TIMEOUT_SEC)
                        .bindIntText(state::requestTimeoutSeconds)
                }
                row("Max Prefix Chars:") {
                    intTextField(range = CodeGhostSettings.Bounds.MIN_PREFIX_CHARS..CodeGhostSettings.Bounds.MAX_PREFIX_CHARS)
                        .bindIntText(state::maxPrefixChars)
                }
                row("Max Suffix Chars:") {
                    intTextField(range = CodeGhostSettings.Bounds.MIN_SUFFIX_CHARS..CodeGhostSettings.Bounds.MAX_SUFFIX_CHARS)
                        .bindIntText(state::maxSuffixChars)
                }
                row("Cross-File Snippets:") {
                    intTextField(range = 0..CodeGhostSettings.Bounds.MAX_CROSS_FILE_SNIPPETS)
                        .bindIntText(state::maxCrossFileSnippets)
                }
                row {
                    checkBox("Single-line ghost suggestions only")
                        .bindSelected(state::singleLineMode)
                }
            }
        }
    }

    override fun apply() {
        super.apply()
        settings.setApiKey(String(apiKeyField.password))
        CompletionCache.getInstance().clear()
    }
}
