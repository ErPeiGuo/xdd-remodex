package com.remodex.mobile.ui.turn

import com.remodex.mobile.core.model.*
import kotlin.test.*

class AntigravityRuntimeControlsTest {
    private val models = listOf(
        CodexModelOption("codex", "codex", "Codex", "", true, emptyList(), null),
        CodexModelOption("antigravity/gemini", "antigravity/gemini", "Gemini", "", false, emptyList(), null),
    )
    private fun controls(thread: String?, selected: String) = buildRuntimeControlsState(models, false, selected, null,
        CodexAccessMode.entries.first(), null, "Loading", "Model", "None", "Auto", "Normal",
        ReasoningEffortTitleStrings("Low", "Medium", "High", "Extra"), threadId = thread)
    @Test fun newDraftCanChooseProviderButExistingThreadIsPinned() {
        assertEquals(2, controls(null, "codex").model.options.size)
        assertEquals(listOf("codex"), controls("native", "codex").model.options.map { it.id })
        val agy = controls("antigravity:native", "antigravity/gemini")
        assertEquals(listOf("antigravity/gemini"), agy.model.options.map { it.id })
        assertTrue(agy.isAntigravity)
        assertFalse(agy.serviceTier.enabled)
        assertTrue(agy.accessMode.enabled)
        assertFalse(agy.reasoningEffort.enabled)

        // An AGY thread whose model is missing/stale-Codex must never inherit a Codex model.
        val agyWithCodexFallback = controls("antigravity:desktop:null-model", "codex")
        assertTrue(agyWithCodexFallback.isAntigravity)
        assertEquals("antigravity/gemini", agyWithCodexFallback.model.selected.id)
        assertEquals(listOf("antigravity/gemini"), agyWithCodexFallback.model.options.map { it.id })

        // ThreadRuntimeSelection.resolve strictly isolates AGY and Codex defaults.
        val selection = com.remodex.mobile.services.ThreadRuntimeSelection(
            com.remodex.mobile.services.ThreadModelSelection("codex", "high"),
        )
        val agyThread = CodexThread(id = "antigravity:desktop:null-model", model = null)
        val codexThread = CodexThread(id = "codex-thread-1", model = null)
        val resolvedAgy = selection.resolve(agyThread.id, listOf(agyThread, codexThread), models)
        assertEquals("antigravity/gemini", resolvedAgy.modelId)
        assertNull(resolvedAgy.reasoningEffort)
        // Selecting an AGY model inside an AGY thread must not overwrite Codex global defaults.
        selection.select(agyThread.id, com.remodex.mobile.services.ThreadModelSelection("antigravity/gemini", null))
        val resolvedCodex = selection.resolve(codexThread.id, listOf(agyThread, codexThread), models)
        assertEquals("codex", resolvedCodex.modelId)
    }
    @Test fun antigravityModelsGroupThinkingLevelsLikeOfficialPicker() {
        val raw = listOf(
            TurnComposerRuntimeOption("antigravity/gemini-4-neon-high", "Gemini 4 Neon (High)"),
            TurnComposerRuntimeOption("antigravity/gemini-4-neon-xhigh", "Gemini 4 Neon (XHigh)"),
            TurnComposerRuntimeOption("antigravity/gemini-4-neon-low", "Gemini 4 Neon (Low)"),
            TurnComposerRuntimeOption("antigravity/gemini-4-neon-medium", "Gemini 4 Neon (Medium)"),
            TurnComposerRuntimeOption("antigravity/gemini-pro-orchestrator-neon", "Orchestrator (Neon)"),
            TurnComposerRuntimeOption("antigravity/gemini-pro-orchestrator", "Orchestrator (Carbon)"),
            TurnComposerRuntimeOption("antigravity/claude-sonnet-5-5-low", "Claude Sonnet 5.5 (Low)"),
            TurnComposerRuntimeOption("antigravity/claude-sonnet-5-5-high", "Claude Sonnet 5.5 (High)"),
        )
        val families = groupAntigravityModelOptions(raw)
        assertEquals(
            listOf("Gemini 4 Neon", "Orchestrator (Neon)", "Orchestrator (Carbon)", "Claude Sonnet 5.5"),
            families.map { it.displayName },
        )
        assertEquals(listOf("low", "medium", "high", "xhigh"), families[0].variants.map { it.effortKey })
        assertEquals(listOf("Low", "Medium", "High", "Extra"), families[0].variants.map { it.effortLabel })
        assertEquals("antigravity/claude-sonnet-5-5-high", families[3].pickOptionForEffort("high").id)
        assertEquals("antigravity/claude-sonnet-5-5-high", families[3].pickOptionForEffort("xhigh").id)
        assertEquals("antigravity/claude-sonnet-5-5-low", families[3].pickOptionForEffort("low").id)
    }
    @Test fun unsupportedQueueDoesNotClearDraftOrDisableTyping() {
        val state = TurnComposerModel(draftText = "next message", threadRunning = true, allowRunningQueue = false)
        assertFalse(state.derive().canSend)
        assertTrue(state.derive().canEditText)
        assertTrue(state.copy(threadRunning = false).derive().canSend)
    }
}
