package com.remodex.mobile.services

import com.remodex.mobile.core.config.FeatureFlags
import android.content.Context
import com.remodex.mobile.core.error.CodexServiceError
import kotlinx.coroutines.isActive
import android.util.Log
import com.remodex.mobile.core.model.CodexBridgeUpdatePrompt
import com.remodex.mobile.core.model.ThreadExecutionState
import com.remodex.mobile.core.model.CodexAccessMode
import com.remodex.mobile.core.model.CodexCollaborationModeKind
import com.remodex.mobile.core.model.CommandExecutionDetails
import com.remodex.mobile.core.model.ContextWindowUsage
import com.remodex.mobile.core.model.CodexMessage
import com.remodex.mobile.core.model.CodexImageAttachment
import com.remodex.mobile.core.model.CodexFileAttachment
import com.remodex.mobile.core.model.CodexModelOption
import com.remodex.mobile.core.model.CodexRateLimitBucket
import com.remodex.mobile.core.model.CodexPairingQRPayload
import com.remodex.mobile.core.model.CodexReviewTarget
import com.remodex.mobile.core.model.CodexSecureSession
import com.remodex.mobile.core.model.CodexServiceTier
import com.remodex.mobile.core.model.CodexTurnMention
import com.remodex.mobile.core.model.CodexTurnSkillMention
import com.remodex.mobile.core.model.CodexThread
import com.remodex.mobile.core.model.CodexTrustedMacRecord
import com.remodex.mobile.core.model.GitStackedActionProgressEvent
import com.remodex.mobile.core.model.JSONValue
import com.remodex.mobile.core.model.PendingApprovalDecision
import com.remodex.mobile.core.model.PendingApprovalRequest
import com.remodex.mobile.core.model.PendingStructuredInputRequest
import com.remodex.mobile.core.model.RPCMessage
import com.remodex.mobile.core.model.ThreadHistoryPaginationState
import com.remodex.mobile.core.persistence.CodexMessagePersistence
import com.remodex.mobile.core.persistence.MacScopedSessionStore
import com.remodex.mobile.core.persistence.TimelinePersistenceWriter
import com.remodex.mobile.core.persistence.SessionPersistence
import com.remodex.mobile.core.protocol.JsonRpcCodec
import com.remodex.mobile.core.security.SecureStore
import com.remodex.mobile.core.notification.RemodexLocalNotificationPresenter
import com.remodex.mobile.core.transport.ConnectionState
import com.remodex.mobile.core.transport.SecureControlMultiplexer
import com.remodex.mobile.data.CodexRepository
import com.remodex.mobile.data.ThreadHostAction
import com.remodex.mobile.data.CommandExecutionDetailsStore
import com.remodex.mobile.data.IncomingEventRouter
import com.remodex.mobile.data.MessageTimelineStore
import com.remodex.mobile.data.QueuedTurnDraft
import com.remodex.mobile.data.QueuedTurnDraftPreview
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.WebSocket

internal const val INITIAL_TIMELINE_TAIL_LIMIT = 48

/**
 * Android counterpart of [CodexService.swift](../../../../../../../../CodexMobile/CodexMobile/Services/CodexService.swift).
 *
 * Split across Kotlin files mirroring Swift extensions:
 * - [CodexServiceConnection] ← CodexService+Connection.swift
 * - [CodexServiceTransport] ← CodexService+Transport.swift
 * - [CodexServiceSecureTransport] ← CodexService+SecureTransport.swift
 * - [CodexServiceMessages] ← CodexService+Messages.swift
 * - [CodexServiceSync] ← CodexService+Sync.swift
 * - [CodexServiceHistory] ← CodexService+History.swift
 * - [CodexServiceVoice] ← CodexService+Voice.swift (bridge auth + ChatGPT transcribe)
 *
 * Push routing remains in [com.remodex.mobile.data.IncomingEventRouter] (Swift: CodexService+Incoming.swift).
 */
class CodexService(
    context: Context,
    internal val httpClient: OkHttpClient,
    internal val httpCallClient: OkHttpClient = httpClient,
    internal val secureStore: SecureStore,
    internal val sessionPersistence: SessionPersistence,
    internal val messagePersistence: CodexMessagePersistence,
    internal val changeLedger: com.remodex.mobile.core.persistence.AIChangeSetPersistence? = null,
) : CodexRepository {
    internal val appContext = context.applicationContext

    internal val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    internal val jsonRpc = JsonRpcCodec(json)

    override val fileTransferBaseUrl: String?
        get() = webSocket?.request()?.url?.newBuilder()?.encodedPath("/")?.query(null)?.fragment(null)?.build()?.toString()

    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Nullable so [resetBridgeSession] can run from extension files (no lateinit [isInitialized] outside the class). */
    internal var controlMux: SecureControlMultiplexer? = null
    internal var wireInbound: Channel<String>? = null
    internal var wireJob: Job? = null

    @Volatile
    internal var webSocket: WebSocket? = null

    @Volatile
    internal var secureSession: CodexSecureSession? = null
    internal val secureSessionLock = Any()
    internal var replayHistoryInvalidated = false

    @Volatile
    internal var sessionReady = false

    /** Cleared when the bridge reports unsupported `voice/transcribe`; legacy auth fallback remains available. */
    @Volatile
    internal var supportsBridgeVoiceAuth: Boolean = true

    /**
     * Cleared when a `turn/start` or `thread/start` error indicates the bridge does not support `serviceTier`
     * for this session; reset in [com.remodex.mobile.services.resetBridgeSession] (parity iOS `supportsServiceTier`).
     */
    @Volatile
    internal var supportsServiceTier: Boolean = true

    @Volatile
    internal var closingByClient: Boolean = false

    internal val wireDropHandling = AtomicBoolean(false)

    internal val pendingRpc = ConcurrentHashMap<String, CompletableDeferred<RPCMessage>>()

    internal val _isSessionReady = MutableStateFlow(false)
    override val isSessionReady: StateFlow<Boolean> = _isSessionReady.asStateFlow()

    internal val predictionStore = ComposerPredictions()
    override val composerPredictions = predictionStore.suggestions
    override fun dismissPredictionForTyping(threadId: String) = predictionStore.typing(threadId)
    override fun dismissComposerPrediction(threadId: String, turnId: String) = predictionStore.dismiss(threadId, turnId)

    internal val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Offline)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    internal val _threads = MutableStateFlow(sessionPersistence.loadCachedThreads())
    override val threads: StateFlow<List<CodexThread>> = _threads.asStateFlow()

    internal val _activeThreadId = MutableStateFlow(sessionPersistence.loadLastActiveThreadId())
    override val activeThreadId: StateFlow<String?> = _activeThreadId.asStateFlow()

    /** Thread id → turn id attivo (running), per Stop / interrupt (J.3). */
    internal val _runningTurnIdByThread = MutableStateFlow<Map<String, String>>(emptyMap())
    override val runningTurnIdByThread: StateFlow<Map<String, String>> = _runningTurnIdByThread.asStateFlow()

    internal val _protectedRunningFallbackThreadIds = MutableStateFlow<Set<String>>(emptySet())
    override val protectedRunningFallbackThreadIds: StateFlow<Set<String>> =
        _protectedRunningFallbackThreadIds.asStateFlow()

    internal val _pendingBranchPickerThreadId = MutableStateFlow<String?>(null)
    override val pendingBranchPickerThreadId: StateFlow<String?> = _pendingBranchPickerThreadId.asStateFlow()

    internal val _availableModels = MutableStateFlow<List<CodexModelOption>>(emptyList())
    override val availableModels: StateFlow<List<CodexModelOption>> = _availableModels.asStateFlow()

    internal val _isLoadingModels = MutableStateFlow(false)
    override val isLoadingModels: StateFlow<Boolean> = _isLoadingModels.asStateFlow()

    internal val _modelsErrorMessage = MutableStateFlow<String?>(null)
    override val modelsErrorMessage: StateFlow<String?> = _modelsErrorMessage.asStateFlow()

    internal val _rateLimitBuckets = MutableStateFlow<List<CodexRateLimitBucket>>(emptyList())
    override val rateLimitBuckets: StateFlow<List<CodexRateLimitBucket>> = _rateLimitBuckets.asStateFlow()

    internal val rateLimitRefreshGuard = RateLimitRefreshGuard()
    internal val _accountUsageDetails = MutableStateFlow(com.remodex.mobile.core.model.AccountUsageDetails())
    override val accountUsageDetails = _accountUsageDetails.asStateFlow()

    internal val _isLoadingRateLimits = MutableStateFlow(false)
    override val isLoadingRateLimits: StateFlow<Boolean> = _isLoadingRateLimits.asStateFlow()

    internal val _rateLimitsErrorMessage = MutableStateFlow<String?>(null)
    override val rateLimitsErrorMessage: StateFlow<String?> = _rateLimitsErrorMessage.asStateFlow()

    internal val _hasResolvedRateLimitsSnapshot = MutableStateFlow(false)

    internal val antigravityAccountLock = Any()
    internal var antigravityAccountLastFetchMs: Long = 0L
    internal var antigravityAccountInFlight: Boolean = false
    internal val _antigravityAccount = MutableStateFlow<com.remodex.mobile.core.model.AntigravityAccountSnapshot?>(null)
    override val antigravityAccount: StateFlow<com.remodex.mobile.core.model.AntigravityAccountSnapshot?> = _antigravityAccount.asStateFlow()
    internal val _isLoadingAntigravityAccount = MutableStateFlow(false)
    override val isLoadingAntigravityAccount: StateFlow<Boolean> = _isLoadingAntigravityAccount.asStateFlow()
    internal val _antigravityAccountError = MutableStateFlow<String?>(null)
    override val antigravityAccountError: StateFlow<String?> = _antigravityAccountError.asStateFlow()

    private val _gitStackedActionProgress =
        MutableSharedFlow<GitStackedActionProgressEvent>(extraBufferCapacity = 16)
    override val gitStackedActionProgress: SharedFlow<GitStackedActionProgressEvent> =
        _gitStackedActionProgress.asSharedFlow()
    override val hasResolvedRateLimitsSnapshot: StateFlow<Boolean> = _hasResolvedRateLimitsSnapshot.asStateFlow()

    internal val _contextWindowUsageByThread = MutableStateFlow<Map<String, ContextWindowUsage>>(emptyMap())
    override val contextWindowUsageByThread: StateFlow<Map<String, ContextWindowUsage>> =
        _contextWindowUsageByThread.asStateFlow()

    internal val _contextWindowUsageLoadingThreads = MutableStateFlow<Set<String>>(emptySet())
    override val contextWindowUsageLoadingThreads: StateFlow<Set<String>> =
        _contextWindowUsageLoadingThreads.asStateFlow()

    internal val _contextWindowUsageErrorByThread = MutableStateFlow<Map<String, String>>(emptyMap())
    override val contextWindowUsageErrorByThread: StateFlow<Map<String, String>> =
        _contextWindowUsageErrorByThread.asStateFlow()
    internal val contextWindowUsageStateLock = Any()
    internal val contextWindowUsageRevisionByThread = mutableMapOf<String, Long>()
    internal val contextWindowUsageLoadingRevisionByThread = mutableMapOf<String, Long>()

    private val runtimeSelection = sessionPersistence.loadRuntimeSelection()
    @Volatile internal var supportsSettingsSync = false
    internal val _conversationEvents = kotlinx.coroutines.flow.MutableSharedFlow<Pair<String, Map<String, JSONValue>>>(extraBufferCapacity = 32)
    override val conversationEvents = _conversationEvents
    internal val liveFollowUps = com.remodex.mobile.data.ThreadFollowUps()
    override val threadFollowUps = liveFollowUps.state
    override suspend fun performFollowUp(threadId: String, row: com.remodex.mobile.data.ThreadFollowUp) {
        val connection = webSocket
        if (row.review) {
            val event = requireNotNull(liveFollowUps.consume(threadId, row))
            sendRequestImpl("thread/approveGuardianDeniedAction", JSONValue.Obj(mapOf("threadId" to JSONValue.Str(threadId), "event" to event)))
        } else {
            val result = sendRequestImpl("thread/turns/list", JSONValue.Obj(mapOf("threadId" to JSONValue.Str(threadId),
                "sortDirection" to JSONValue.Str("desc"), "limit" to JSONValue.NumLong(1))))
            val last = result.result?.objectValue?.get("data")?.arrayValue?.firstOrNull()?.objectValue
            check(webSocket === connection && last?.get("id")?.stringValue == row.turn && last["status"]?.stringValue == "failed" &&
                threadId !in _runningTurnIdByThread.value && threadId !in _protectedRunningFallbackThreadIds.value) {
                "The conversation has changed. Refresh before continuing."
            }
            liveFollowUps.consume(threadId, row)
            startTurnInternal(threadId, "Continue from where you stopped. Check what already completed before repeating any actions.")
        }
    }
    internal val turnPatches = TurnPatchCapture()
    internal val catalogVerifier = CatalogVerifier()
    internal val runtimeWriteMutex = kotlinx.coroutines.sync.Mutex()
    internal val threadRuntimeSelection = ThreadRuntimeSelection(
        ThreadModelSelection(runtimeSelection.selectedModelId, runtimeSelection.selectedReasoningEffort),
    )

    internal val _selectedModelId = MutableStateFlow(runtimeSelection.selectedModelId)
    override val selectedModelId: StateFlow<String?> = _selectedModelId.asStateFlow()

    internal val _selectedReasoningEffort = MutableStateFlow(runtimeSelection.selectedReasoningEffort)
    override val selectedReasoningEffort: StateFlow<String?> = _selectedReasoningEffort.asStateFlow()

    internal val _selectedAccessMode =
        MutableStateFlow(
            runCatching {
                runtimeSelection.selectedAccessMode?.let { CodexAccessMode.valueOf(it) }
            }.getOrNull() ?: CodexAccessMode.onRequest,
        )
    internal val executionStates = MutableStateFlow<Map<String, ThreadExecutionState>>(emptyMap())
    override val threadExecutionStates = executionStates.asStateFlow()
    override suspend fun refreshThreadExecution(threadId: String) = refreshExecutionFromOwner(threadId)
    override suspend fun setThreadAccessMode(threadId: String, mode: CodexAccessMode) = writeExecutionAccess(threadId, mode)

    override val selectedAccessMode: StateFlow<CodexAccessMode> = _selectedAccessMode.asStateFlow()

    internal val _selectedServiceTier =
        MutableStateFlow(
            runCatching {
                runtimeSelection.selectedServiceTier?.let { CodexServiceTier.valueOf(it) }
            }.getOrNull(),
        )
    override val selectedServiceTier: StateFlow<CodexServiceTier?> = _selectedServiceTier.asStateFlow()

    internal val _pendingApprovalRequest = MutableStateFlow<PendingApprovalRequest?>(null)
    override val pendingApprovalRequest: StateFlow<PendingApprovalRequest?> =
        _pendingApprovalRequest.asStateFlow()

    override val conversationQuestionsByThread get() = messageTimelineStore.conversationQuestionsByThread
    override val questionThreadIds get() = messageTimelineStore.questionThreadIds
    internal val questionSubmissionMutex = Mutex()
    internal val _pendingStructuredInputRequests = MutableStateFlow<Map<String, PendingStructuredInputRequest>>(emptyMap())
    override val pendingStructuredInputRequests = _pendingStructuredInputRequests.asStateFlow()
    override suspend fun answerConversationQuestions(threadId: String, request: com.remodex.mobile.core.model.CodexStructuredUserInputRequest, answers: Map<String, List<String>>, allowHistorical: Boolean) =
        answerConversationQuestionsInternal(threadId, request, answers, allowHistorical)
    override suspend fun skipConversationQuestions(threadId: String, request: com.remodex.mobile.core.model.CodexStructuredUserInputRequest) =
        skipConversationQuestionsInternal(threadId, request)

    internal val _pendingStructuredInputRequest = MutableStateFlow<PendingStructuredInputRequest?>(null)
    override val pendingStructuredInputRequest: StateFlow<PendingStructuredInputRequest?> =
        _pendingStructuredInputRequest.asStateFlow()

    internal val _bridgeUpdatePrompt = MutableStateFlow<CodexBridgeUpdatePrompt?>(null)
    override val bridgeUpdatePrompt: StateFlow<CodexBridgeUpdatePrompt?> =
        _bridgeUpdatePrompt.asStateFlow()

    /**
     * Once per session after [markServiceTierUnsupportedForCurrentBridge]; cleared on [resetBridgeSession]
     * (parity iOS `hasPresentedServiceTierBridgeUpdatePrompt`).
     */
    @Volatile
    internal var hasPresentedServiceTierBridgeUpdatePrompt: Boolean = false

    /** Cleared in [resetBridgeSession] (parity iOS `supportsThreadFork`). */
    @Volatile
    internal var supportsThreadFork: Boolean = true

    @Volatile
    internal var hasPresentedThreadForkBridgeUpdatePrompt: Boolean = false

    internal val macScopedSessionStore = MacScopedSessionStore(sessionPersistence, appContext)

    internal val _trustedDevices = MutableStateFlow<List<CodexTrustedMacRecord>>(emptyList())
    override val trustedDevices: StateFlow<List<CodexTrustedMacRecord>> = _trustedDevices.asStateFlow()

    internal val _switchingDeviceId = MutableStateFlow<String?>(null)
    override val switchingDeviceId: StateFlow<String?> = _switchingDeviceId.asStateFlow()

    internal val _deviceSwitchNotice = MutableStateFlow<String?>(null)
    override val deviceSwitchNotice: StateFlow<String?> = _deviceSwitchNotice.asStateFlow()

    internal val _currentTrustedMacDeviceId = MutableStateFlow<String?>(null)
    override val currentTrustedMacDeviceId: StateFlow<String?> = _currentTrustedMacDeviceId.asStateFlow()

    internal val _previousTrustedMacDeviceId = MutableStateFlow<String?>(null)
    override val previousTrustedMacDeviceId: StateFlow<String?> = _previousTrustedMacDeviceId.asStateFlow()

    internal val _relayMacDeviceId = MutableStateFlow<String?>(null)
    override val relayMacDeviceId: StateFlow<String?> = _relayMacDeviceId.asStateFlow()

    internal var trustedSessionResolveClientLazy: CodexTrustedSessionResolveClient? = null
    internal val deviceSwitchMutex = Mutex()
    internal val threadRefreshMutex = Mutex()
    internal val connectionLifecycleMutex = Mutex()
    @Volatile internal var connectionGeneration: Long = 0
    internal var wireDropGeneration: Long? = null
    internal var isCancellingDeviceSwitch = false
    internal var macScopedContextOverrideDeviceId: String? = null
    internal var suspendAutomaticMacScopedPersistence = false
    internal var isApplyingMacScopedState = false

    internal val hostQueue = RemoteTurnQueue(
        QueueOutbox({ appContext.noBackupFilesDir.resolve("turn-queue") }, messagePersistence::messageHistoryKey),
        { currentTrustedMacDeviceId.value }, { sessionReady }, { connectionGeneration }, { activeThreadId.value },
        { method, fields, expected, epoch -> sendGuardedRequest(method, fields) {
            if (!sessionReady || connectionGeneration != epoch || currentTrustedMacDeviceId.value != expected)
                throw CodexServiceError.Disconnected
        } },
        { stage, failure -> Log.e("RemodexQueue", stage, failure) },
    )

    internal val pendingApprovalQueue = linkedMapOf<String, PendingApprovalRequest>()
    internal val pendingApprovalResponders =
        ConcurrentHashMap<String, (PendingApprovalDecision) -> Unit>()
    internal val pendingStructuredInputResponders =
        ConcurrentHashMap<String, (answersByQuestionId: Map<String, List<String>>) -> Unit>()

    internal val timelinePersistenceWriter = TimelinePersistenceWriter(
        scope = scope,
        save = messagePersistence::save,
        onFailure = { deviceId, threadCount, error ->
            Log.e(
                "CodexService",
                "operation=timeline-cache stage=encrypted-save attempt=1 " +
                    "deviceScoped=${deviceId != null} threadCount=$threadCount",
                error,
            )
        },
    )

    internal val messageTimelineStore =
        MessageTimelineStore(
            initialMessages =
                loadMacScopedInitialMessages(
                    macDeviceId = normalizedCurrentTrustedMacDeviceId(),
                ),
            saveMessages = { messages ->
                timelinePersistenceWriter.submit(messages, resolvedMacScopedPersistenceDeviceId())
            },
            onHistoryTrimmed = { ids ->
                hydratedThreadIds.removeAll(ids)
                _threadHistoryPaginationByThread.update { states ->
                    states + ids.associateWith {
                        ThreadHistoryPaginationState(requiresHistoryReload = true,
                            initialLoadRevision = historyLoadRevision.incrementAndGet())
                    }
                }
                // Re-establish just the newest page's cursor before the next upward gesture.
                // Inactive threads remain evicted until selected; never walk older pages here.
                _activeThreadId.value?.takeIf { it in ids && sessionReady }?.let { id ->
                    scope.launch {
                        try { syncThreadHistoryInternal(id, force = true) }
                        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (_: Exception) { /* syncThreadHistoryInternal records the stage and original failure. */ }
                    }
                }
            },
        )
    internal val commandExecutionDetailsStore = CommandExecutionDetailsStore()

    /** Local-only background alerts (turn completion, approvals, structured input). */
    internal val localNotificationPresenter = RemodexLocalNotificationPresenter(appContext)

    override val messagesByThread: StateFlow<Map<String, List<CodexMessage>>> =
        messageTimelineStore.messagesByThread
    override val commandExecutionDetailsByItemId: StateFlow<Map<String, CommandExecutionDetails>> =
        commandExecutionDetailsStore.detailsByItemId

    override val turnDraftQueueDepthByThread: StateFlow<Map<String, Int>> =
        hostQueue.depths
    override val turnDraftQueuePreviewByThread: StateFlow<Map<String, List<QueuedTurnDraftPreview>>> =
        hostQueue.previews

    internal val hydratedThreadIds = Collections.synchronizedSet(mutableSetOf<String>())
    internal val _threadHistoryPaginationByThread =
        MutableStateFlow<Map<String, ThreadHistoryPaginationState>>(emptyMap())
    override val threadHistoryPaginationByThread: StateFlow<Map<String, ThreadHistoryPaginationState>> =
        _threadHistoryPaginationByThread.asStateFlow()
    internal val _loadingOlderHistoryThreadIds = MutableStateFlow<Set<String>>(emptySet())
    override val loadingOlderHistoryThreadIds: StateFlow<Set<String>> =
        _loadingOlderHistoryThreadIds.asStateFlow()
    internal val _olderHistoryErrorByThread = MutableStateFlow<Map<String, String>>(emptyMap())
    override val olderHistoryErrorByThread: StateFlow<Map<String, String>> =
        _olderHistoryErrorByThread.asStateFlow()
    internal val runningTurnStateLock = Any()
    internal val threadStatusRefreshGuard = ThreadStatusRefreshGuard()

    /** Thread ids that already received a successful `thread/resume` this session — parity iOS `resumedThreadIDs`. */
    internal val resumedThreadIds = Collections.synchronizedSet(mutableSetOf<String>())

    /**
     * In-flight same-thread rebind: preferred cwd until [thread/list]/[thread/read] match (parity
     * iOS [authoritativeProjectPathByThreadID] / [moveThreadToProjectPath]).
     */
    internal val authoritativeProjectPathByThreadId = ConcurrentHashMap<String, String>()

    internal val persistedThreadRenameById =
        ConcurrentHashMap<String, String>().also {
            it.putAll(sessionPersistence.loadThreadRenames())
        }

    /** First Codex managed worktree path associated with a thread for handoff heuristics. */
    internal val associatedManagedWorktreePathByThreadId =
        ConcurrentHashMap<String, String>().also {
            it.putAll(sessionPersistence.loadAssociatedManagedWorktreePaths())
        }

    internal val codexSidebar = CodexSidebarController()
    override val sidebarActivity get() = codexSidebar.state
    override suspend fun markThreadRead(threadId: String, deviceId: String, revision: String) = markCodexThreadRead(threadId, deviceId, revision)
    override suspend fun setThreadPinned(threadId: String, deviceId: String, pinned: Boolean) = setCodexThreadPinned(threadId, deviceId, pinned)

    init {
        initializeTrustedDeviceState()
        scope.launch { syncAiServiceCatalog() }
        normalizedCurrentTrustedMacDeviceId()?.let { deviceId ->
            loadMacScopedLocalState(deviceId)
            loadMacScopedDefaultsState(deviceId)
        }
        syncActiveThreadRuntimeSelection()
        scope.launch {
            combine(currentTrustedMacDeviceId, isSessionReady, activeThreadId) { _, _, _ -> Unit }
                .collect { refreshTurnQueue() }
        }
        scope.launch {
            for (signal in hostQueue.wake) {
                try { hostQueue.sync() }
                catch (cancel: kotlinx.coroutines.CancellationException) { if (!kotlinx.coroutines.currentCoroutineContext().isActive) throw cancel }
                catch (failure: Exception) {
                    Log.e("RemodexQueue", "restore queue", failure)
                    activeThreadId.value?.let { hostQueue.errors.value += it to (failure.message ?: failure.javaClass.name) }
                }
            }
        }
        scope.launch {
            currentTrustedMacDeviceId.collect { device ->
                codexSidebar.reset(device)
            }
        }
        scope.launch {
            combine(_activeThreadId, _threads, _availableModels) { _, _, _ -> Unit }.collect {
                syncActiveThreadRuntimeSelection()
            }
        }
        scope.launch {
            runCatching { messagePersistence.migrateLegacyMonolithToPerThreadIfNeeded() }
        }
    }

    /**
     * When set, [sendRequestImpl] (not handshake) uses this instead of the wire. Used for JVM tests.
     * Parity: iOS [requestTransportOverride] on [CodexService] for `CodexThreadProjectRoutingTests`.
     */
    @Volatile
    internal var testRpcRequestHandler: (suspend (String, JSONValue?) -> RPCMessage)? = null
    internal val historyReversions = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()
    internal val sourceReplacements = java.util.concurrent.ConcurrentHashMap<String, Long>()
    internal val latestCatalogEvents = java.util.concurrent.ConcurrentHashMap<String, Long>()
    internal val hostEventSequence = java.util.concurrent.atomic.AtomicLong()
    internal val loadingHistory = ThreadHistoryRequests()
    internal val historyLoadRevision = java.util.concurrent.atomic.AtomicLong()
    override val loadingHistoryThreadIds: StateFlow<Set<String>> get() = loadingHistory.activeThreadIds
    internal var supportsTurnCollaborationMode = true
    internal var supportsStructuredSkillInput = true
    internal var supportsStructuredMentionInput = true

    internal val incomingRouter by lazy {
        IncomingEventRouter(
            scope = scope,
            threads = _threads,
            activeThreadId = _activeThreadId,
            messageTimeline = messageTimelineStore,
            commandDetailsStore = commandExecutionDetailsStore,
            onRequestThreadSync = {
                scope.launch {
                    if (sessionReady) {
                        runCatching { refreshThreadsInternal() }
                    }
                }
            },
            onHydrateThread = { tid ->
                scope.launch(Dispatchers.IO) {
                    if (sessionReady) {
                        runCatching { syncThreadHistoryInternal(tid, force = false) }
                    }
                }
            },
            onTurnLifecycle = { th, t ->
                if (t != null) {
                    noteTurnStarted(th, t)
                } else {
                    noteProtectedRunningFallback(th, true)
                }
            },
            onTurnFinished = { th -> noteTurnFinished(th) },
            onPredictionTurnStarted = predictionStore::started,
            onPredictionInvalidated = predictionStore::invalidate,
            onPredictionSource = { thread, turn ->
                if (_activeThreadId.value == thread) predictionStore.completed(thread, turn)?.let { requestComposerPrediction(it) }
            },
            onTurnCompletedActivity = { th, _ ->
                if (_activeThreadId.value != th) hydratedThreadIds.remove(th)
                scheduleAuthoritativeAntigravityCatchUp(th)
                recheckDeferredHistoryAfterTurn(th)
                // Read/unread comes from Codex receipts, never from inferred local completions.
                scope.launch {
                    if (sessionReady) try { refreshThreadsInternal() }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (failure: Exception) { Log.e("RemodexSidebar", "operation=turn-completed stage=refresh", failure) }
                }
            },
            isTurnStreamingActive = { threadId, turnId ->
                val runMap = _runningTurnIdByThread.value
                val fb = _protectedRunningFallbackThreadIds.value
                val activeTid = runMap[threadId]
                when {
                    turnId.isNullOrBlank() -> activeTid != null || fb.contains(threadId)
                    else ->
                        activeTid == turnId ||
                            (activeTid == null && fb.contains(threadId))
                }
            },
            shouldAutoApproveRequests = { false },
            onApprovalRequest = { request, respond ->
                enqueuePendingApprovalRequest(request, respond)
            },
            onStructuredInputRequest = { request, respond ->
                enqueuePendingStructuredInputRequest(request, respond)
            },
            onAccountUpdated = {
                synchronized(rateLimitRefreshGuard) {
                    if (!rateLimitRefreshGuard.awaitingReconnect) {
                        clearAccountQuota()
                        scope.launch(Dispatchers.IO) { refreshRateLimitsInternal() }
                    }
                }
            },
            onRateLimitsUpdated = { params -> handleRateLimitsUpdatedParams(params) },
            onThreadContextUsageLive = { tid, usage -> applyLiveContextWindowUsage(tid, usage) },
            resolveAmbiguousUsageThreadId = { resolveFallbackSingleThreadForUsage() },
            remapThreadFromServer = { t -> applyPersistedThreadRename(applyAuthoritativeProjectPathToServerThread(t)) },
            persistedThreadRename = { tid -> persistedThreadRename(tid) },
            onRunCompletionAttention = { th, turn, kind -> notifyRunCompletionAttention(th, turn, kind) },
            onGitStackedActionProgress = { event ->
                _gitStackedActionProgress.tryEmit(event)
            },
        )
    }

    internal fun noteProtectedRunningFallback(
        threadId: String,
        active: Boolean,
    ) {
        val th = threadId.trim()
        if (th.isEmpty()) return
        synchronized(runningTurnStateLock) {
            threadStatusRefreshGuard.changed(th)
            _protectedRunningFallbackThreadIds.value =
                if (active) {
                    _protectedRunningFallbackThreadIds.value + th
                } else {
                    _protectedRunningFallbackThreadIds.value - th
                }
        }
    }

    internal fun noteTurnStarted(
        threadId: String,
        turnId: String,
    ) {
        val th = threadId.trim()
        val t = turnId.trim()
        if (th.isEmpty() || t.isEmpty()) return
        threadRuntimeSelection.noteMaterialized(th)
        synchronized(runningTurnStateLock) {
            threadStatusRefreshGuard.changed(th)
            _runningTurnIdByThread.value = _runningTurnIdByThread.value + (th to t)
            _protectedRunningFallbackThreadIds.value = _protectedRunningFallbackThreadIds.value - th
        }
    }

    internal fun scheduleAuthoritativeAntigravityCatchUp(threadId: String) {
        val tid = threadId.trim()
        if (!sessionReady || !tid.startsWith("antigravity:")) return
        hydratedThreadIds.remove(tid)
        if (_activeThreadId.value != tid) return
        val generation = connectionGeneration
        scope.launch(Dispatchers.IO) {
            if (!sessionReady || connectionGeneration != generation || _activeThreadId.value != tid) return@launch
            try {
                syncThreadHistoryInternal(tid, force = true, replaceInFlight = true)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w("RemodexHistory", "operation=agy-catchup thread=$tid", failure)
            }
        }
    }

    internal fun noteTurnFinished(threadId: String) {
        val th = threadId.trim()
        if (th.isEmpty()) return
        val turnId = _runningTurnIdByThread.value[th]
        synchronized(runningTurnStateLock) {
            threadStatusRefreshGuard.changed(th)
            _runningTurnIdByThread.value = _runningTurnIdByThread.value.filterKeys { it != th }
            _protectedRunningFallbackThreadIds.value = _protectedRunningFallbackThreadIds.value - th
        }
        scope.launch {
            messageTimelineStore.finishStreamingMessages(th, turnId)
        }
    }

    /** Single running thread fallback for legacy token usage events without explicit thread id. */
    internal fun resolveFallbackSingleThreadForUsage(): String? {
        val running = _runningTurnIdByThread.value.keys
        val fb = _protectedRunningFallbackThreadIds.value
        val candidates = running + fb
        return candidates.singleOrNull()
    }

    override suspend fun connect(
        serverUrl: String,
        token: String,
        role: String?,
    ) = connectImpl(serverUrl, token, role)

    override suspend fun disconnect() = disconnectImpl()

    override suspend fun sleepInBackground() = withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
        disconnectImpl(preservePresentationState = true)
        messageTimelineStore.retainHistoryWindow(null, reading = false)
        commandExecutionDetailsStore.clear()
        timelinePersistenceWriter.saveNow(messagesByThread.value, resolvedMacScopedPersistenceDeviceId())
    }

    override suspend fun resolveReconnectSnapshot(
        snapshot: com.remodex.mobile.core.persistence.RelaySessionSnapshot,
        relayHostOverride: String,
    ) = withContext(Dispatchers.IO) {
        val targetId = snapshot.relayMacDeviceId ?: snapshot.lastTrustedMacDeviceId
        val trusted = trustedMacRecord(targetId)
        if (trusted == null) {
            snapshot
        } else {
            try {
                val relay = snapshot.relayUrl ?: trusted.relayURL.orEmpty()
                val resolved = trustedSessionResolveClient().resolveTrustedMacSession(
                    trusted,
                    com.remodex.mobile.pairing.applyRelayHostOverride(relay, relayHostOverride),
                )
                applyResolvedTrustedSession(resolved, relay)
                sessionPersistence.loadRelaySnapshot()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("RemodexReconnect", "Reconnect failed stage=trusted_session_resolve attempt=1", e)
                throw e
            }
        }
    }

    override suspend fun setActiveThreadId(threadId: String?) = setActiveThreadIdImpl(threadId)

    override suspend fun refreshModels() = refreshModelsForRepository()

    override suspend fun setSelectedModelId(modelId: String?) = setSelectedModelIdForRepository(modelId)

    override suspend fun setSelectedReasoningEffort(reasoningEffort: String?) =
        setSelectedReasoningEffortForRepository(reasoningEffort)

    override suspend fun setSelectedAccessMode(accessMode: CodexAccessMode) =
        setSelectedAccessModeForRepository(accessMode)

    override suspend fun setSelectedServiceTier(serviceTier: CodexServiceTier?) =
        setSelectedServiceTierForRepository(serviceTier)

    override suspend fun setThreadCollaborationMode(
        threadId: String,
        mode: CodexCollaborationModeKind,
    ) = setThreadCollaborationModeForRepository(threadId, mode)

    override suspend fun resolvePendingApproval(
        requestId: String,
        decision: PendingApprovalDecision,
    ) = resolvePendingApprovalForRepository(requestId, decision)

    override suspend fun resolvePendingStructuredInput(
        requestId: String,
        answersByQuestionId: Map<String, List<String>>,
    ) = resolvePendingStructuredInputForRepository(requestId, answersByQuestionId)

    override fun dismissBridgeUpdatePrompt() {
        _bridgeUpdatePrompt.value = null
    }

    override suspend fun refreshThreads() =
        withContext(Dispatchers.IO) {
            refreshThreadsInternal()
        }

    override suspend fun syncThreadHistory(
        threadId: String,
        force: Boolean,
    ) = withContext(Dispatchers.IO) {
        syncThreadHistoryInternal(threadId, force)
    }

    override suspend fun loadOlderThreadHistory(threadId: String) = withContext(Dispatchers.IO) {
        loadOlderThreadHistoryInternal(threadId)
    }

    override suspend fun retainHistoryWindow(threadId: String, reading: Boolean, readerId: String?) = withContext(Dispatchers.Default) {
        if (_activeThreadId.value == threadId) messageTimelineStore.retainHistoryWindow(threadId, reading, readerId)
    }

    override suspend fun releaseHistoryWindow(threadId: String, readerId: String) = withContext(Dispatchers.Default) {
        messageTimelineStore.releaseHistoryWindow(threadId, readerId)
    }

    override suspend fun refreshConversation(threadId: String) = withContext(Dispatchers.IO) {
        refreshConversationInternal(threadId)
    }

    override suspend fun reconcileEditedConversation(threadId: String, removedTurnId: String) = withContext(Dispatchers.IO) {
        // An acknowledgement can arrive after reconnect, when the native notification was missed.
        if (!sessionReady) throw CodexServiceError.Disconnected
        loadingHistory.remove(threadId)
        hydratedThreadIds.remove(threadId)
        _threadHistoryPaginationByThread.value = _threadHistoryPaginationByThread.value - threadId
        messageTimelineStore.removeTurnMessages(threadId, removedTurnId)
        syncThreadHistoryInternal(threadId, force = true, replaceInFlight = true)
    }

    override suspend fun refreshRateLimits() = refreshRateLimitsForRepository()

    override suspend fun refreshAntigravityAccount(force: Boolean) =
        refreshAntigravityAccountForRepository(force)

    override suspend fun refreshContextWindowUsage(threadId: String) =
        refreshContextWindowUsageForRepository(threadId)

    override suspend fun refreshUsageStatus(threadId: String?, force: Boolean) =
        refreshUsageStatusForRepository(threadId, force)

    override fun shouldAutoRefreshUsageStatus(threadId: String?): Boolean =
        shouldAutoRefreshUsageStatusForRepository(threadId)

    override suspend fun sendRequest(
        method: String,
        params: JSONValue?,
    ): RPCMessage {
        // Defense in depth: a stale UI callback must not manage a repository.
        if (!FeatureFlags.gitIntegrationEnabled && method.startsWith("git/")) {
            throw UnsupportedOperationException(
                "App Git integration is disabled (operation=$method, stage=client_policy)",
            )
        }
        val generation = connectionGeneration
        val response = sendRequestImpl(method, params)
        if (method == "account/profiles/switch" && response.result?.objectValue?.get("status")?.stringValue == "restart_scheduled") {
            synchronized(rateLimitRefreshGuard) {
                if (connectionGeneration == generation) clearAccountQuota(waitForReconnect = true)
            }
        }
        return response
    }

    override suspend fun renameThread(
        threadId: String,
        name: String,
    ) = renameThreadForRepository(threadId, name)

    override suspend fun deleteThreadLocally(threadId: String) = deleteThreadLocallyForRepository(threadId)

    override suspend fun performThreadAction(threadId: String, deviceId: String, action: ThreadHostAction) =
        performThreadActionOnHost(threadId, deviceId, action)

    override suspend fun unarchiveThread(threadId: String) = changeThreadArchive(threadId, false)

    override suspend fun archiveThreadGroup(threadIds: List<String>) = archiveThreadGroupForRepository(threadIds)

    override suspend fun deleteLocalThreadGroup(threadIds: List<String>) = deleteLocalThreadGroupForRepository(threadIds)

    override suspend fun transcribeBridgeVoiceWav(
        wavBytes: ByteArray,
        durationSeconds: Double,
    ): String = transcribeBridgeVoiceWavImpl(wavBytes, durationSeconds)

    override suspend fun loadComposerDraft(threadId: String): String =
        withContext(Dispatchers.IO) {
            val tid = threadId.trim().takeIf { it.isNotEmpty() } ?: return@withContext ""
            macScopedSessionStore.loadComposerDrafts(resolvedMacScopedPersistenceDeviceId())[tid].orEmpty()
        }

    override suspend fun saveComposerDraft(
        threadId: String,
        draft: String,
    ) = withContext(Dispatchers.IO) {
        macScopedSessionStore.saveComposerDraft(
            macDeviceId = resolvedMacScopedPersistenceDeviceId(),
            threadId = threadId,
            draft = draft,
        )
    }

    override suspend fun clearComposerDraft(threadId: String) =
        withContext(Dispatchers.IO) {
            macScopedSessionStore.clearComposerDraft(
                macDeviceId = resolvedMacScopedPersistenceDeviceId(),
                threadId = threadId,
            )
        }

    override suspend fun startThread(
        model: String?,
        cwd: String?,
        serviceTier: String?,
    ): CodexThread =
        startThreadForRepository(
            model = model,
            cwd = cwd,
            serviceTier = serviceTier,
        )

    override suspend fun createThreadForFirstTurn(
        model: String?,
        cwd: String?,
        serviceTier: String?,
    ): CodexThread = withContext(Dispatchers.IO) {
        createThreadInternal(model, cwd, serviceTier).also { publishThreads(upsertThreadRow(_threads.value, it)) }
    }

    override fun requestBranchPickerForThread(threadId: String) {
        val tid = CodexThread.normalizeIdentifier(threadId) ?: return
        _pendingBranchPickerThreadId.value = tid
    }

    override fun consumeBranchPickerRequest(threadId: String) {
        val tid = CodexThread.normalizeIdentifier(threadId) ?: return
        if (_pendingBranchPickerThreadId.value == tid) {
            _pendingBranchPickerThreadId.value = null
        }
    }

    override suspend fun forkThread(
        sourceThreadId: String,
        targetProjectPath: String?,
    ): CodexThread = forkThreadForRepository(sourceThreadId, targetProjectPath)

    override suspend fun enqueueTurnDraft(
        threadId: String,
        text: String,
        attachments: List<CodexImageAttachment>,
        skillMentions: List<CodexTurnSkillMention>,
        fileMentions: List<CodexTurnMention>,
        collaborationMode: CodexCollaborationModeKind?,
        deviceId: String?,
        requestId: String,
        composerText: String?,
        files: List<CodexFileAttachment>,
    ) = withContext(Dispatchers.IO) {
        if (deviceId == currentTrustedMacDeviceId.value &&
            messageTimelineStore.isUserMessageConfirmed(threadId, requestId)) return@withContext
        hostQueue.enqueue(requireNotNull(deviceId) { "No paired queue device" }, threadId,
            QueuedTurnDraft(requestId, text, attachments, skillMentions,
                fileMentions, collaborationMode, composerText, files))
        // A retry may move into the durable queue while another turn is running.
        // Only retire its exact failed bubble after staging succeeds on this device.
        if (deviceId == currentTrustedMacDeviceId.value) {
            messageTimelineStore.discardFailedUserMessage(threadId, requestId)
        }
    }

    override val queueErrors = hostQueue.errors.asStateFlow()
    override fun refreshTurnQueue() { hostQueue.wake.trySend(Unit) }
    override suspend fun removeQueuedTurnDraft(threadId: String, draftId: String, deviceId: String?, forEdit: Boolean) =
        withContext(Dispatchers.IO) { hostQueue.take(requireNotNull(deviceId), threadId, draftId, forEdit) }
    override suspend fun steerQueuedTurn(threadId: String, draftId: String, turnId: String, deviceId: String?) =
        withContext(Dispatchers.IO) { hostQueue.steer(requireNotNull(deviceId), threadId, draftId, turnId) }

    override suspend fun startTurn(
        threadId: String,
        text: String,
        attachments: List<CodexImageAttachment>,
        skillMentions: List<CodexTurnSkillMention>,
        fileMentions: List<CodexTurnMention>,
        collaborationMode: CodexCollaborationModeKind?,
        localMessageId: String?,
    ) = startTurnForRepository(threadId, text, attachments, skillMentions, fileMentions, collaborationMode, localMessageId)

    override suspend fun steerTurn(
        threadId: String,
        expectedTurnId: String,
        text: String,
        attachments: List<CodexImageAttachment>,
        skillMentions: List<CodexTurnSkillMention>,
        fileMentions: List<CodexTurnMention>,
    ) = steerTurnForRepository(threadId, expectedTurnId, text, attachments, skillMentions, fileMentions)

    override suspend fun startReview(
        threadId: String,
        target: CodexReviewTarget,
        baseBranch: String?,
    ) = startReviewForRepository(threadId, target, baseBranch)

    override suspend fun interruptTurn(
        threadId: String,
        turnId: String?,
    ) = interruptTurnForRepository(threadId, turnId)

    override suspend fun sendNotification(
        method: String,
        params: JSONValue?,
    ) = sendNotificationImpl(method, params)

    override suspend fun moveThreadToProjectPath(
        threadId: String,
        projectPath: String,
    ) = withContext(Dispatchers.IO) {
        moveThreadToProjectPathImpl(threadId, projectPath)
    }

    override fun currentAuthoritativeProjectPathFor(threadId: String) =
        currentAuthoritativeProjectPathForImpl(threadId)

    override fun associatedManagedWorktreePathFor(threadId: String) =
        associatedManagedWorktreePathForImpl(threadId)

    override suspend fun switchToTrustedDevice(deviceId: String) = switchToTrustedDeviceImpl(deviceId)

    override suspend fun switchToScannedDevice(payload: CodexPairingQRPayload) = switchToScannedDeviceImpl(payload)

    override suspend fun cancelDeviceSwitch() = cancelDeviceSwitchImpl()

    override fun setDeviceMenuVisible(
        deviceId: String,
        visible: Boolean,
    ) {
        com.remodex.mobile.ui.mydevices.MyDeviceMenuVisibilityStore.setVisible(visible, deviceId)
        refreshTrustedDevices()
    }

    override fun forgetTrustedDevice(deviceId: String) {
        forgetTrustedDeviceImpl(deviceId)
    }
}
