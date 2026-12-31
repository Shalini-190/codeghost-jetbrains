<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# CodeGhost Changelog

## [Unreleased]

### Added

- Debounced native inline ghost-text provider (`DebouncedInlineCompletionProvider`) with speculative prefix-continuation LRU cache.
- Cross-file Jaccard + recency FIM context ranker (`ContextBuilder`) and delimiter-balanced response sanitizer (`SuggestionSanitizer`).
- Pluggable OpenAI-compatible, raw FIM, Ollama FIM, and companion Python AST-context proxy endpoints with JetBrains `PasswordSafe` storage.
- Live telemetry tool window with endpoint health probe, cache invalidation, and HTML-escaped rendering.

## [0.1.0] - 2026-12-31

### Added

- Initial release of CodeGhost Autocomplete plugin and FastAPI companion server.
