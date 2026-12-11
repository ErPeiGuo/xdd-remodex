package com.remodex.mobile.services

import com.remodex.mobile.core.model.CodexModelOption
import com.remodex.mobile.core.model.CodexThread
import com.remodex.mobile.core.model.JSONValue

internal data class ThreadModelSelection(val modelId: String?, val reasoningEffort: String?)

/** Explicit mobile choices belong to their conversation; desktop metadata is otherwise authoritative. */
internal class ThreadRuntimeSelection(var defaults: ThreadModelSelection) {
    private val overrides = mutableMapOf<String, ThreadModelSelection>()

    private data class Revision(val epoch: String, val revision: Long, val timestamp: Long)
    private val revisions = mutableMapOf<String, Revision>()
    private val reportedEfforts = mutableSetOf<String>()
    private val fastThreads = mutableSetOf<String>()
    private val reportedTiers = mutableSetOf<String>()
    private val changes = mutableMapOf<String, Long>()
    private val freshThreads = mutableMapOf<String, Long>()
    @Synchronized fun noteCreated(id: String, generation: Long) { freshThreads[id] = generation }
    @Synchronized fun awaitingFirstTurn(id: String, generation: Long): Boolean = freshThreads[id] == generation
    @Synchronized fun noteMaterialized(id: String) { freshThreads.remove(id) }
    @Synchronized fun fastTier(id: String?): Boolean = id in fastThreads
    @Synchronized fun hasTier(id: String?): Boolean = id in reportedTiers
    @Synchronized fun snapshotVersion(id: String): Long = changes[id] ?: 0L

    /** Native resume returns the complete settings outside `thread`, even without a bridge cache. */
    @Synchronized fun observeSnapshot(id: String, current: ThreadModelSelection, fields: Map<String, JSONValue>, before: Long): Boolean {
        if (snapshotVersion(id) != before) return false
        val patch = buildMap {
            fields["model"]?.let { put("model", it) }
            if ("reasoningEffort" in fields) put("reasoningEffort", fields.getValue("reasoningEffort"))
            else if ("effort" in fields) put("reasoningEffort", fields.getValue("effort"))
            fields["serviceTier"]?.let { put("serviceTier", it) }
        }
        if (patch.isEmpty()) return false
        apply(id, current, patch)
        return true
    }

    @Synchronized fun confirm(id: String, current: ThreadModelSelection, row: Map<String, JSONValue>): Boolean {
        val next = Revision(row["epoch"]?.stringValue ?: return false, row["revision"]?.longValue ?: return false,
            row["updatedAt"]?.longValue ?: return false)
        val prev = revisions[id]
        if (prev != null && (if (prev.epoch == next.epoch) next.revision <= prev.revision else next.timestamp <= prev.timestamp)) return false
        revisions[id] = next
        apply(id, current, row)
        return true
    }

    private fun apply(id: String, current: ThreadModelSelection, row: Map<String, JSONValue>) {
        changes[id] = snapshotVersion(id) + 1
        val previousSelection = overrides[id] ?: current
        overrides[id] = ThreadModelSelection(if ("model" in row) row["model"]?.stringValue else previousSelection.modelId,
            if ("reasoningEffort" in row) row["reasoningEffort"]?.stringValue else previousSelection.reasoningEffort)
        if ("reasoningEffort" in row) reportedEfforts.add(id)
        if ("serviceTier" in row) {
            reportedTiers.add(id)
            if (row["serviceTier"]?.stringValue in setOf("priority", "fast")) fastThreads.add(id) else fastThreads.remove(id)
        }
    }

    @Synchronized
    fun resolve(threadId: String?, threads: List<CodexThread>, models: List<CodexModelOption>): ThreadModelSelection {
        val thread = threads.firstOrNull { it.id == threadId }
        val isAntigravityThread = threadId?.startsWith("antigravity:")
        val scopedModels = if (isAntigravityThread != null) {
            models.filter { it.model.startsWith("antigravity/") == isAntigravityThread }
        } else {
            models
        }
        fun matchesProvider(id: String?): Boolean =
            id != null && (isAntigravityThread == null || id.startsWith("antigravity/") == isAntigravityThread)

        val selected = overrides[threadId]?.takeIf { matchesProvider(it.modelId) }
            ?: thread?.model?.takeIf { it.isNotBlank() && matchesProvider(it) }?.let { ThreadModelSelection(it, thread.reasoningEffort) }
            ?: defaults.takeIf { matchesProvider(it.modelId) }
            ?: ThreadModelSelection(null, null)
        val selectedId = selected.modelId?.trim()?.takeIf { it.isNotEmpty() }
        val model = if (selectedId != null) {
            scopedModels.firstOrNull { it.id == selectedId || it.model == selectedId }
        } else {
            scopedModels.firstOrNull { it.isDefault } ?: scopedModels.firstOrNull()
        }
        val supported = model?.supportedReasoningEfforts.orEmpty().map { it.reasoningEffort }
        val effort = selected.reasoningEffort?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedEffort = when {
            isAntigravityThread == true -> null
            threadId in reportedEfforts -> effort
            overrides[threadId] == null && thread?.reasoningEffort != null -> effort
            supported.isEmpty() -> effort
            effort in supported -> effort
            model?.defaultReasoningEffort in supported -> model?.defaultReasoningEffort
            "medium" in supported -> "medium"
            else -> supported.firstOrNull()
        }
        return ThreadModelSelection(model?.model?.takeIf { it.isNotBlank() } ?: selectedId ?: model?.id, resolvedEffort)
    }

    @Synchronized
    fun select(threadId: String?, selection: ThreadModelSelection) {
        if (threadId == null || !threadId.startsWith("antigravity:")) {
            defaults = selection
        }
        if (threadId != null) {
            overrides[threadId] = selection
            changes[threadId] = snapshotVersion(threadId) + 1
        }
    }

    @Synchronized fun selectTier(id: String, fast: Boolean) {
        reportedTiers.add(id)
        if (fast) fastThreads.add(id) else fastThreads.remove(id)
        changes[id] = snapshotVersion(id) + 1
    }

    @Synchronized
    fun reset(selection: ThreadModelSelection) {
        overrides.clear()
        revisions.clear()
        fastThreads.clear()
        reportedTiers.clear()
        changes.clear()
        freshThreads.clear()
        reportedEfforts.clear()
        defaults = selection
    }
}
