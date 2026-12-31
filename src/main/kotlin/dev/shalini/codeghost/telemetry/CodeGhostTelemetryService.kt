package dev.shalini.codeghost.telemetry

import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@Service(Service.Level.PROJECT)
class CodeGhostTelemetryService(@Suppress("UNUSED_PARAMETER") project: Project) {

    data class Snapshot(
        val totalRequests: Int,
        val cacheHits: Int,
        val speculativeHits: Int,
        val apiCalls: Int,
        val avgLatencyMs: Long,
        val lastSource: String,
        val lastContextFiles: List<String>,
        val lastSuggestionPreview: String,
        val lastError: String?
    )

    private val totalRequests = AtomicInteger(0)
    private val cacheHits = AtomicInteger(0)
    private val speculativeHits = AtomicInteger(0)
    private val apiCalls = AtomicInteger(0)
    private val totalLatencyMs = AtomicLong(0)

    @Volatile private var lastSource = "idle"
    @Volatile private var lastSuggestionPreview = "(none yet)"
    @Volatile private var lastError: String? = null
    private val lastContextFiles = CopyOnWriteArrayList<String>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun recordCacheHit(speculative: Boolean, contextFiles: List<String>, suggestion: String, latencyMs: Long) {
        totalRequests.incrementAndGet()
        cacheHits.incrementAndGet()
        if (speculative) speculativeHits.incrementAndGet()
        totalLatencyMs.addAndGet(latencyMs)
        updateDetails(if (speculative) "speculative_cache" else "exact_cache", contextFiles, suggestion, null)
    }

    fun recordApiCompletion(source: String, contextFiles: List<String>, suggestion: String, latencyMs: Long) {
        totalRequests.incrementAndGet()
        apiCalls.incrementAndGet()
        totalLatencyMs.addAndGet(latencyMs)
        updateDetails(source, contextFiles, suggestion, null)
    }

    fun recordError(message: String) {
        lastError = message
        notifyListeners()
    }

    fun reset() {
        totalRequests.set(0)
        cacheHits.set(0)
        speculativeHits.set(0)
        apiCalls.set(0)
        totalLatencyMs.set(0)
        lastSource = "idle"
        lastSuggestionPreview = "(none yet)"
        lastError = null
        lastContextFiles.clear()
        notifyListeners()
    }

    fun snapshot(): Snapshot {
        val count = totalRequests.get()
        val avg = if (count == 0) 0L else totalLatencyMs.get() / count
        return Snapshot(
            totalRequests = count,
            cacheHits = cacheHits.get(),
            speculativeHits = speculativeHits.get(),
            apiCalls = apiCalls.get(),
            avgLatencyMs = avg,
            lastSource = lastSource,
            lastContextFiles = lastContextFiles.toList(),
            lastSuggestionPreview = lastSuggestionPreview,
            lastError = lastError
        )
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    private fun updateDetails(source: String, contextFiles: List<String>, suggestion: String, error: String?) {
        lastSource = source
        lastContextFiles.clear()
        lastContextFiles.addAll(contextFiles)
        lastSuggestionPreview = suggestion.replace('\n', ' ').take(96)
        lastError = error
        notifyListeners()
    }

    private fun notifyListeners() {
        listeners.forEach { it() }
    }
}
