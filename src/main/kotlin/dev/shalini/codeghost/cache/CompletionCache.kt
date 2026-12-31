package dev.shalini.codeghost.cache

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service

@Service(Service.Level.APP)
class CompletionCache(private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {

    @Suppress("unused")
    constructor() : this(DEFAULT_MAX_ENTRIES)

    data class CacheResult(
        val completion: String,
        val speculativeMatch: Boolean
    )

    private data class CacheKey(
        val filePath: String,
        val languageId: String,
        val providerMode: String,
        val modelName: String,
        val singleLineMode: Boolean,
        val prefix: String,
        val suffixHead: String
    )

    private val entries = object : LinkedHashMap<CacheKey, String>(maxEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, String>): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun put(
        filePath: String,
        languageId: String,
        prefix: String,
        suffix: String,
        completion: String,
        providerMode: String = "",
        modelName: String = "",
        singleLineMode: Boolean = false
    ) {
        if (completion.isEmpty()) return
        val key = CacheKey(
            filePath = filePath,
            languageId = languageId,
            providerMode = providerMode,
            modelName = modelName,
            singleLineMode = singleLineMode,
            prefix = prefix.takeLast(PREFIX_WINDOW_CHARS),
            suffixHead = suffix.take(SUFFIX_WINDOW_CHARS)
        )
        entries[key] = completion
    }

    @Synchronized
    fun get(
        filePath: String,
        languageId: String,
        prefix: String,
        suffix: String,
        providerMode: String = "",
        modelName: String = "",
        singleLineMode: Boolean = false
    ): CacheResult? {
        val normPrefix = prefix.takeLast(PREFIX_WINDOW_CHARS)
        val normSuffix = suffix.take(SUFFIX_WINDOW_CHARS)
        val exactKey = CacheKey(filePath, languageId, providerMode, modelName, singleLineMode, normPrefix, normSuffix)
        entries[exactKey]?.let { return CacheResult(it, speculativeMatch = false) }

        // Speculative prefix continuation: serve remaining suggestion suffix when user types ahead.
        for ((key, value) in entries.entries.reversed()) {
            if (
                key.filePath != filePath ||
                key.languageId != languageId ||
                key.providerMode != providerMode ||
                key.modelName != modelName ||
                key.singleLineMode != singleLineMode ||
                key.suffixHead != normSuffix
            ) {
                continue
            }
            if (normPrefix.length > key.prefix.length && normPrefix.startsWith(key.prefix)) {
                val typedDelta = normPrefix.substring(key.prefix.length)
                if (typedDelta.length <= value.length && value.startsWith(typedDelta)) {
                    val remaining = value.substring(typedDelta.length)
                    if (remaining.isNotEmpty()) {
                        return CacheResult(remaining, speculativeMatch = true)
                    }
                }
            }
        }
        return null
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun size(): Int = entries.size

    companion object {
        const val DEFAULT_MAX_ENTRIES = 256
        private const val PREFIX_WINDOW_CHARS = 512
        private const val SUFFIX_WINDOW_CHARS = 128

        fun getInstance(): CompletionCache =
            ApplicationManager.getApplication().getService(CompletionCache::class.java)
    }
}
