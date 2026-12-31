# CodeGhost — Context-Aware JetBrains Inline Autocomplete

**CodeGhost** is a fast, Fill-in-the-Middle (FIM) inline code autocomplete plugin built on `JetBrains/intellij-platform-plugin-template` with an optional Python AST-context & inference companion server.

## Architecture

1. **Kotlin JetBrains Plugin (`src/main/kotlin/dev/shalini/codeghost/`)**
   - **Native Ghost Text (`DebouncedInlineCompletionProvider`):** Uses the IntelliJ Platform `com.intellij.inline.completion.provider` extension point (`InlineCompletionSingleSuggestion` + `InlineCompletionGrayTextElement`), preserving coroutine cancellation across rapid keystrokes and native `Tab` / word-level acceptance.
   - **Speculative Prefix-Continuation LRU Cache (`CompletionCache`):** Caches completions (`256` entries) and serves sub-millisecond continuations when the user's subsequent keystrokes match the prefix of an active cached suggestion—avoiding redundant API calls.
   - **Cross-File Context Assembly (`ContextBuilder`):** Bounded prefix/suffix FIM windowing (preserving imports/headers under truncation) plus Jaccard + recency ranking across open editor tabs (`<|file_sep|>`).
   - **Post-Processing Guardrails (`SuggestionSanitizer`):** Strips markdown fences, echoed prefix tokens, and trailing suffix overlaps (preventing doubled brackets/tokens).
   - **Secure Config & Telemetry (`CodeGhostSettings`, `CodeGhostConfigurable`, `CodeGhostToolWindowFactory`):** Stores API keys in JetBrains `PasswordSafe` (or env vars `CODEGHOST_API_KEY` / `GROQ_API_KEY` / `OPENAI_API_KEY`) and exposes a live tool window tracking latency, cache hit rate, cross-file snippets, and endpoint health probes.

2. **Companion Python AST-Context & FIM Proxy (`backend/`)**
   - **FastAPI Server (`backend/app.py`):** Compresses cross-file Python snippets via `ast.parse` into top-level class/function signatures before sending FIM prompts to Groq / OpenAI-compatible inference endpoints, backed by a thread-safe LRU cache and deterministic offline fallback when no API key is configured.

## Quick Start

### 1. Build & Test the JetBrains Plugin
```bash
./gradlew test buildPlugin
```
This runs unit and `BasePlatformTestCase` integration tests and packages the installable plugin `.zip` under `build/distributions/`.

To launch a sandboxed IntelliJ IDEA instance with CodeGhost installed:
```bash
./gradlew runIde
```

Configure in **Settings -> Tools -> CodeGhost Autocomplete** (or set `GROQ_API_KEY` / `OPENAI_API_KEY` / `CODEGHOST_API_KEY`).

### 2. Optional: Run the Companion Python AST-Context Server
```bash
cd backend
pip install -r requirements.txt
pytest
uvicorn app:app --host 127.0.0.1 --port 8787
```
Then set **Provider Mode** to `python_proxy` inside **Settings -> Tools -> CodeGhost Autocomplete**.
