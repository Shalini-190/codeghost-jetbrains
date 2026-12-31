package dev.shalini.codeghost.settings

import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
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
                    comboBox(
                        listOf(
                            CodeGhostSettings.PROVIDER_OPENAI_COMPATIBLE,
                            CodeGhostSettings.PROVIDER_PYTHON_PROXY,
                            CodeGhostSettings.PROVIDER_OLLAMA_FIM
                        )
                    ).bindItem(state::providerMode) { state.providerMode = it ?: CodeGhostSettings.PROVIDER_OPENAI_COMPATIBLE }
                }
                row("API Base URL:") {
                    textField()
                        .bindText(state::apiBaseUrl)
                        .align(AlignX.FILL)
                        .comment("OpenAI-compatible base URL (e.g. https://api.groq.com/openai/v1 or http://localhost:11434)")
                }
                row("Model Name:") {
                    textField()
                        .bindText(state::modelName)
                        .align(AlignX.FILL)
                        .comment("e.g. llama-3.3-70b-versatile, qwen2.5-coder:7b, gpt-4o-mini")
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
                    intTextField(range = 40..1500).bindIntText(state::debounceMs)
                }
                row("Max Output Tokens:") {
                    intTextField(range = 16..512).bindIntText(state::maxTokens)
                }
                row("Max Prefix Chars:") {
                    intTextField(range = 400..12000).bindIntText(state::maxPrefixChars)
                }
                row("Max Suffix Chars:") {
                    intTextField(range = 100..4000).bindIntText(state::maxSuffixChars)
                }
                row("Cross-File Snippets:") {
                    intTextField(range = 0..6).bindIntText(state::maxCrossFileSnippets)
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
    }
}
