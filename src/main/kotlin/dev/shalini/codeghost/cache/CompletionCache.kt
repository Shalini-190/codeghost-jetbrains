package dev.shalini.codeghost.cache

class CompletionCache(private val maxEntries: Int = 256) {

    data class CacheResult(
        val completion: String,
        val speculativeMatch: Boolean
    )

    private data class CacheKey(
        val filePath: String,
        val languageId: String,
        val prefix: String,
        val suffixHead: String
    )

    private val entries = object : LinkedHashMap<CacheKey, String>(maxEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, String>): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun put(filePath: String, languageId: String, prefix: String, suffix: String, completion: String) {
        if (completion.isEmpty()) return
        val key = CacheKey(
            filePath = filePath,
            languageId = languageId,
            prefix = prefix.takeLast(512),
            suffixHead = suffix.take(128)
        )
        entries[key] = completion
    }

    @Synchronized
    fun get(filePath: String, languageId: String, prefix: String, suffix: String): CacheResult? {
        val normPrefix = prefix.takeLast(512)
        val normSuffix = suffix.take(128)
        val exactKey = CacheKey(filePath, languageId, normPrefix, normSuffix)
        entries[exactKey]?.let { return CacheResult(it, speculativeMatch = false) }

        // Speculative prefix continuation: if user typed characters matching the start of a prior suggestion.
        for ((key, value) in entries.entries.reversed()) {
            if (key.filePath != filePath || key.languageId != languageId || key.suffixHead != normSuffix) {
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
}
