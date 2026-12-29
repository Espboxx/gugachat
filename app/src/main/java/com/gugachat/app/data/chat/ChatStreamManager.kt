package com.gugachat.app.data.chat

import android.content.Context
import androidx.room.withTransaction
import com.gugachat.app.core.i18n.AppLanguage
import com.gugachat.app.core.i18n.EnStrings
import com.gugachat.app.core.i18n.ZhStrings
import com.gugachat.app.core.i18n.fmt
import com.gugachat.app.core.runtime.AppForegroundTracker
import com.gugachat.app.core.runtime.RuntimeKeepAliveController
import com.gugachat.app.core.runtime.RuntimeKeepAliveService
import com.gugachat.app.core.storage.AppSettings
import com.gugachat.app.core.storage.SettingsStore
import com.gugachat.app.core.theme.ToastController
import com.gugachat.app.data.api.ApiException
import com.gugachat.app.data.api.ChatTokenUsageDto
import com.gugachat.app.data.api.DirectProtocolCodec
import com.gugachat.app.data.api.OnlineChatApi
import com.gugachat.app.data.api.OnlineChatCompletionRequestDto
import com.gugachat.app.data.api.OnlineChatModelDto
import com.gugachat.app.data.api.WireChatMessageDto
import com.gugachat.app.data.local.AppDatabase
import com.gugachat.app.data.local.toDomain
import com.gugachat.app.data.local.toEntity
import com.gugachat.app.domain.chat.ChatConversation
import com.gugachat.app.domain.chat.ChatMessage
import com.gugachat.app.domain.chat.CompactionOutcome
import com.gugachat.app.domain.chat.ContextBuilder
import com.gugachat.app.domain.chat.ContextCompactor
import com.gugachat.app.domain.chat.ConversationMode
import com.gugachat.app.domain.chat.EpisodeConsolidator
import com.gugachat.app.domain.chat.MemoryEpisode
import com.gugachat.app.domain.chat.MemoryExtractor
import com.gugachat.app.domain.chat.MessageUsage
import com.gugachat.app.domain.chat.MessageVariant
import com.gugachat.app.domain.chat.NovelChapter
import com.gugachat.app.domain.chat.NovelEngine
import com.gugachat.app.domain.chat.NovelLoreEntry
import com.gugachat.app.domain.chat.OutputLengthPolicy
import com.gugachat.app.domain.chat.RpChoice
import com.gugachat.app.domain.chat.RpEngine
import com.gugachat.app.domain.chat.TimelineReconciler
import com.gugachat.app.domain.chat.TokenEstimator
import com.gugachat.app.domain.chat.WorldbookEvalResult
import com.gugachat.app.domain.chat.activeVariant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

data class ActiveStreamSession(
    val conversationId: String,
    val streamingMessage: ChatMessage,
    val charsGenerated: Int = 0,
    val isStreaming: Boolean = true,
    val statusHint: String? = null,
    val error: String? = null,
)

data class StreamLaunchRequest(
    val conversation: ChatConversation,
    val groupId: Long,
    val modelId: String,
    val existingMessageForVariant: ChatMessage? = null,
    val continuePrefixText: String? = null,
    val overrideMessages: List<com.gugachat.app.data.api.WireChatMessageDto>? = null,
    val draftText: String = "",
    val mutedRecallKeys: Set<String> = emptySet(),
    val modelMetaOverride: OnlineChatModelDto? = null,
)

internal interface StreamKeepAliveGateway {
    fun acquireWork(taskId: String, label: String, onStopRequested: (() -> Unit)? = null)
    fun updateProgress(taskId: String, label: String, charCount: Int)
    fun releaseWork(taskId: String)
}

internal interface StreamContextGateway {
    suspend fun assembleContext(
        conv: ChatConversation,
        msgs: List<ChatMessage>,
        groupId: Long,
        modelId: String,
        modelMetaOverride: OnlineChatModelDto? = null,
        episodesOverride: List<MemoryEpisode>? = null,
        assistantPrefill: String = "",
        draftText: String = "",
        mutedRecallKeys: Set<String> = emptySet(),
    ): AssembledChatPayload

    suspend fun compactOnOverflow(
        conv: ChatConversation,
        messages: List<ChatMessage>,
        fallbackGroupId: Long,
        fallbackModel: String,
    ): CompactionOutcome?

    suspend fun updateTokenCalibration(
        conv: ChatConversation,
        tracking: SentPayloadTracking,
        usage: MessageUsage,
    ): ChatConversation
}

internal interface StreamCompletionGateway {
    suspend fun streamOnce(
        request: OnlineChatCompletionRequestDto,
        onTextDelta: (String) -> Unit,
        onReasoningDelta: (String) -> Unit,
        onUsageSet: (MessageUsage) -> Unit,
        onRetryAttempt: (attempt: Int, maxRetries: Int, error: Throwable) -> Unit,
        onResetForRetry: () -> Unit,
    )
}

internal interface StreamPersistenceGateway {
    suspend fun getMessages(convId: String): List<ChatMessage>
    suspend fun upsertMessageSnapshot(msg: ChatMessage)
    suspend fun saveCompactionOutcome(conv: ChatConversation, outcome: CompactionOutcome): List<MemoryEpisode>
    suspend fun finalizeTurnTransaction(
        convId: String,
        fallbackConv: ChatConversation,
        assistantTemplate: ChatMessage,
        rawContent: String,
        reasoning: String,
        usage: MessageUsage?,
        continuePrefixText: String?,
        worldbookResult: WorldbookEvalResult?,
        updatedTokenCalibration: Double?,
        onEndingUnlockedToast: ((String) -> Unit)? = null,
    ): Pair<ChatConversation, ChatMessage>

    suspend fun abortOrphanStreamingMessages()
}

/**
 * Application-scoped streaming orchestration service holding concurrent per-conversation
 * SSE streams decoupled from Android configuration changes and ViewModel lifecycle.
 *
 * All Room reads and transactional commits inside [finalizeTurnTransaction] are strictly
 * keyed by `convId` inside `database.withTransaction` to guarantee zero cross-session bleed
 * when multiple conversations stream concurrently.
 */
class ChatStreamManager internal constructor(
    private val scope: CoroutineScope,
    private val keepAlive: StreamKeepAliveGateway,
    private val contextGateway: StreamContextGateway,
    private val completionGateway: StreamCompletionGateway,
    private val persistenceGateway: StreamPersistenceGateway,
    private val schedulePostTurnMaintenance: (ChatConversation) -> Unit = {},
    private val scheduleVectorIndexing: (String) -> Unit = {},
    private val completionNotifier: (String, ChatConversation, ChatMessage) -> Unit = { _, _, _ -> },
    private val isAppForeground: () -> Boolean = { true },
    private val toastShower: (String, Boolean) -> Unit = { _, _ -> },
    private val retryHintFormatter: (Int, Int) -> String = { attempt, max -> "Retrying ($attempt/$max)..." },
    private val compactingNoticeProvider: () -> String = { "Context compacted automatically, retrying..." },
    private val endingBannerProvider: () -> String = { "Ending unlocked" },
    private val clearTransientMutes: () -> Unit = {},
    private val isAppEnglish: () -> Boolean = { false },
    private val autoContinueHintFormatter: (actual: Int, target: Int, pass: Int, maxPasses: Int) -> String = { actual, target, pass, maxPasses ->
        "Short reply ($actual/$target), auto-continuing ($pass/$maxPasses)..."
    },
) {
    constructor(
        appContext: Context,
        scope: CoroutineScope,
        database: AppDatabase,
        settingsStore: SettingsStore,
        settingsState: StateFlow<AppSettings>,
        onlineChatApi: OnlineChatApi,
        contextAssembler: ChatContextAssembler,
        retrievalCoordinator: RetrievalCoordinator,
        foregroundTracker: AppForegroundTracker,
        keepAliveController: RuntimeKeepAliveController,
        toastController: ToastController,
    ) : this(
        scope = scope,
        keepAlive = object : StreamKeepAliveGateway {
            override fun acquireWork(taskId: String, label: String, onStopRequested: (() -> Unit)?) {
                keepAliveController.acquireWork(taskId = taskId, label = label, onStopRequested = onStopRequested)
            }

            override fun updateProgress(taskId: String, label: String, charCount: Int) {
                keepAliveController.updateProgress(taskId = taskId, label = label, charCount = charCount)
            }

            override fun releaseWork(taskId: String) {
                keepAliveController.releaseWork(taskId)
            }
        },
        contextGateway = object : StreamContextGateway {
            override suspend fun assembleContext(
                conv: ChatConversation,
                msgs: List<ChatMessage>,
                groupId: Long,
                modelId: String,
                modelMetaOverride: OnlineChatModelDto?,
                episodesOverride: List<MemoryEpisode>?,
                assistantPrefill: String,
                draftText: String,
                mutedRecallKeys: Set<String>,
            ): AssembledChatPayload = contextAssembler.assembleContext(
                conv = conv,
                msgs = msgs,
                groupId = groupId,
                modelId = modelId,
                modelMetaOverride = modelMetaOverride,
                episodesOverride = episodesOverride,
                assistantPrefill = assistantPrefill,
                draftText = draftText,
                mutedRecallKeys = mutedRecallKeys,
            )

            override suspend fun compactOnOverflow(
                conv: ChatConversation,
                messages: List<ChatMessage>,
                fallbackGroupId: Long,
                fallbackModel: String,
            ): CompactionOutcome? = ContextCompactor.compactNow(
                chatApi = onlineChatApi,
                conversation = conv,
                messages = messages,
                fallbackGroupId = fallbackGroupId,
                fallbackModel = fallbackModel,
            )

            override suspend fun updateTokenCalibration(
                conv: ChatConversation,
                tracking: SentPayloadTracking,
                usage: MessageUsage,
            ): ChatConversation {
                if (tracking.hasUndecayedImages || tracking.estimatedRawTokens <= 0) return conv
                val usageDto = ChatTokenUsageDto(
                    prompt_tokens = usage.promptTokens,
                    completion_tokens = usage.completionTokens,
                    total_tokens = usage.totalTokens,
                    cache_read_input_tokens = usage.cacheReadInputTokens,
                )
                val actualInput = DirectProtocolCodec.totalInputTokens(tracking.protocol, usageDto)
                if (actualInput == null || actualInput < 200) return conv
                val settings = settingsStore.currentSettings()
                val currentFactor = settings.tokenCalibrationMap[tracking.calibrationKey]
                    ?: conv.tokenCalibration.takeIf { it in 0.60..1.60 }
                    ?: 1.0
                val updatedFactor = TokenEstimator.updateCalibrationEma(
                    currentFactor = currentFactor,
                    actualPromptTokens = actualInput,
                    estimatedRawTokens = tracking.estimatedRawTokens,
                )
                settingsStore.updateTokenCalibration(tracking.calibrationKey, updatedFactor)
                return conv.copy(tokenCalibration = updatedFactor)
            }
        },
        completionGateway = object : StreamCompletionGateway {
            override suspend fun streamOnce(
                request: OnlineChatCompletionRequestDto,
                onTextDelta: (String) -> Unit,
                onReasoningDelta: (String) -> Unit,
                onUsageSet: (MessageUsage) -> Unit,
                onRetryAttempt: (attempt: Int, maxRetries: Int, error: Throwable) -> Unit,
                onResetForRetry: () -> Unit,
            ) {
                onlineChatApi.streamCompletion(
                    request = request,
                    onDelta = onTextDelta,
                    onReasoning = onReasoningDelta,
                    onUsage = { u ->
                        onUsageSet(
                            MessageUsage(
                                promptTokens = u.prompt_tokens,
                                completionTokens = u.completion_tokens,
                                totalTokens = u.total_tokens,
                                cacheReadInputTokens = u.effectiveCacheReadTokens,
                            ),
                        )
                    },
                    onRetryAttempt = onRetryAttempt,
                    onResetForRetry = onResetForRetry,
                )
            }
        },
        persistenceGateway = RoomStreamPersistenceGateway(database),
        schedulePostTurnMaintenance = BackgroundTurnMaintenance(
            scope = scope,
            database = database,
            onlineChatApi = onlineChatApi,
            retrievalCoordinator = retrievalCoordinator,
        )::scheduleIfEnabled,
        scheduleVectorIndexing = { convId ->
            retrievalCoordinator.scheduleConversationIndexingFromDb(
                scope = scope,
                database = database,
                conversationId = convId,
            )
        },
        completionNotifier = { convId, conv, finalMsg ->
            val isEn = settingsState.value.language == AppLanguage.EN
            val title = conv.title.ifBlank { if (isEn) "Reply ready" else "回复已生成" }
            val preview = finalMsg.content.trim().take(120).ifEmpty {
                if (isEn) "Generation completed in background" else "后台生成已完成，点击查看回复"
            }
            val notifId = 1104 + (convId.hashCode() and 0x0FFF)
            RuntimeKeepAliveService.completionNotice(
                context = appContext,
                title = title,
                message = preview,
                notificationId = notifId,
            )
        },
        isAppForeground = { foregroundTracker.isAppForeground },
        toastShower = { msg, isError -> toastController.show(msg, isError = isError) },
        retryHintFormatter = { attempt, max ->
            val s = if (settingsState.value.language == AppLanguage.EN) EnStrings else ZhStrings
            s.chat.streamingRetrying.fmt("attempt" to attempt, "max" to max)
        },
        compactingNoticeProvider = {
            val s = if (settingsState.value.language == AppLanguage.EN) EnStrings else ZhStrings
            s.chat.compactingProgress
        },
        endingBannerProvider = {
            val s = if (settingsState.value.language == AppLanguage.EN) EnStrings else ZhStrings
            s.rp.endingUnlockedBanner
        },
        isAppEnglish = { settingsState.value.language == AppLanguage.EN },
        autoContinueHintFormatter = { actual, target, pass, maxPasses ->
            if (settingsState.value.language == AppLanguage.EN) {
                "Short reply ($actual/$target), auto-continuing ($pass/$maxPasses)..."
            } else {
                "字数不足 ($actual/$target)，自动续写中 ($pass/$maxPasses)…"
            }
        },
    )

    private val jobsLock = Any()
    private val activeJobs = HashMap<String, Job>()

    private val _activeSessions = MutableStateFlow<Map<String, ActiveStreamSession>>(emptyMap())
    val activeSessions: StateFlow<Map<String, ActiveStreamSession>> = _activeSessions.asStateFlow()

    private val _lastCommittedMessages = MutableStateFlow<Map<String, ChatMessage>>(emptyMap())
    val lastCommittedMessages: StateFlow<Map<String, ChatMessage>> = _lastCommittedMessages.asStateFlow()

    private val _turnCommittedEvents = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val turnCommittedEvents: SharedFlow<String> = _turnCommittedEvents.asSharedFlow()

    private val _lastWaterlineByConv = MutableStateFlow<Map<String, com.gugachat.app.domain.chat.BuiltChatContext>>(emptyMap())
    val lastWaterlineByConv: StateFlow<Map<String, com.gugachat.app.domain.chat.BuiltChatContext>> = _lastWaterlineByConv.asStateFlow()

    fun isStreaming(conversationId: String): Boolean =
        synchronized(jobsLock) { activeJobs[conversationId]?.isActive == true } ||
            _activeSessions.value[conversationId]?.isStreaming == true

    fun clearCommittedBridge(conversationId: String, messageId: String) {
        _lastCommittedMessages.update { cur ->
            val existing = cur[conversationId]
            if (existing?.id == messageId) cur - conversationId else cur
        }
    }

    fun clearLastCommittedMessage(conversationId: String) {
        _lastCommittedMessages.update { it - conversationId }
    }

    fun clearConversationCaches(conversationId: String) {
        _lastCommittedMessages.update { it - conversationId }
        _lastWaterlineByConv.update { it - conversationId }
    }

    suspend fun recoverOrphanStreams() {
        persistenceGateway.abortOrphanStreamingMessages()
    }

    fun cancelStream(conversationId: String) {
        val job = synchronized(jobsLock) { activeJobs[conversationId] }
        job?.cancel()
    }

    suspend fun cancelStreamAndWait(conversationId: String) {
        val job = synchronized(jobsLock) { activeJobs[conversationId] }
        if (job != null) {
            job.cancel()
            try {
                job.join()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
            }
        }
    }

    fun startStream(request: StreamLaunchRequest): Boolean {
        val conv = request.conversation
        val convId = conv.id
        val taskId = "stream:$convId"
        val keepAliveLabel = conv.title.trim().ifBlank { "GuGuChat" }

        synchronized(jobsLock) {
            val existing = activeJobs[convId]
            if (existing != null && existing.isActive) {
                return false
            }
            val job = scope.launch {
                keepAlive.acquireWork(
                    taskId = taskId,
                    label = keepAliveLabel,
                    onStopRequested = { cancelStream(convId) },
                )
                try {
                    runStreamForConversation(request = request, taskId = taskId, keepAliveLabel = keepAliveLabel)
                } finally {
                    withContext(NonCancellable) {
                        keepAlive.releaseWork(taskId)
                        _activeSessions.update { it - convId }
                        synchronized(jobsLock) {
                            if (activeJobs[convId] === coroutineContext[Job]) {
                                activeJobs.remove(convId)
                            }
                        }
                    }
                }
            }
            activeJobs[convId] = job
            return true
        }
    }

    private suspend fun runStreamForConversation(
        request: StreamLaunchRequest,
        taskId: String,
        keepAliveLabel: String,
    ) {
        val conv = request.conversation
        val convId = conv.id
        val isContinue = request.continuePrefixText != null
        val allMsgs = persistenceGateway.getMessages(convId)
        val nextSeq = request.existingMessageForVariant?.seq ?: ((allMsgs.maxOfOrNull { it.seq } ?: 0) + 1)
        val assistantId = request.existingMessageForVariant?.id ?: UUID.randomUUID().toString()
        val preservedVariants = preservePreviousVariants(conv, request.existingMessageForVariant)
        val assistantStart = ChatMessage(
            id = assistantId,
            conversationId = convId,
            role = "assistant",
            content = request.continuePrefixText.orEmpty(),
            reasoning = "",
            model = request.modelId,
            createdAt = request.existingMessageForVariant?.createdAt ?: System.currentTimeMillis(),
            seq = nextSeq,
            rpChoices = request.existingMessageForVariant?.rpChoices.orEmpty(),
            novelChoices = request.existingMessageForVariant?.novelChoices.orEmpty(),
            status = "streaming",
            variants = preservedVariants,
            activeVariantIndex = request.existingMessageForVariant?.activeVariantIndex ?: 0,
        )

        val streamLock = Any()
        val contentBuf = StringBuilder()
        val reasoningBuf = StringBuilder()
        var bestPartialContent = ""
        var bestPartialReasoning = ""
        var latestUsage: MessageUsage? = null
        var reasoningStartMs: Long? = null
        var reasoningDurationMs: Long? = null
        var lastUiEmitMs = 0L
        var lastDbFlushMs = System.currentTimeMillis()
        var lastKeepAlivePushMs = 0L
        var lastKeepAliveChars = 0
        var uiDirty = false
        var finalized = false
        var activeResolvedPrefill: String? = null
        var autoContinuePrefix: String? = null
        var activeAutoContinueHint: String? = null

        fun isFinalized(): Boolean = synchronized(streamLock) { finalized }

        fun mergeWithPrefill(raw: String): String {
            val pre = activeResolvedPrefill
            if (pre.isNullOrEmpty()) return raw
            if (raw.isEmpty()) return pre
            return if (raw.startsWith(pre)) raw else "$pre$raw"
        }

        fun buildSnapshotLocked(status: String = "streaming", error: String? = null): ChatMessage {
            val baseUsage = latestUsage
            val effectiveUsage = if (reasoningDurationMs != null) {
                (baseUsage ?: MessageUsage()).copy(reasoningDurationMs = reasoningDurationMs)
            } else {
                baseUsage
            }
            val merged = when {
                isContinue -> combineContinueText(request.continuePrefixText, contentBuf.toString())
                autoContinuePrefix != null -> combineContinueText(autoContinuePrefix, contentBuf.toString())
                else -> mergeWithPrefill(contentBuf.toString())
            }
            return assistantStart.copy(
                content = merged,
                reasoning = reasoningBuf.toString(),
                reasoningDurationMs = reasoningDurationMs,
                usage = effectiveUsage,
                status = status,
                error = error,
            )
        }

        fun buildSnapshot(status: String = "streaming", error: String? = null): ChatMessage =
            synchronized(streamLock) { buildSnapshotLocked(status, error) }

        suspend fun persistInterruptedMessage(status: String, error: String? = null) {
            val isBufEmpty = synchronized(streamLock) {
                if (contentBuf.isEmpty() && bestPartialContent.isNotEmpty()) contentBuf.append(bestPartialContent)
                if (reasoningBuf.isEmpty() && bestPartialReasoning.isNotEmpty()) reasoningBuf.append(bestPartialReasoning)
                contentBuf.isEmpty() && autoContinuePrefix.isNullOrEmpty()
            }
            val msg = if (isContinue && request.existingMessageForVariant != null && isBufEmpty) {
                request.existingMessageForVariant
            } else {
                buildSnapshot(status = status, error = error)
            }
            _lastCommittedMessages.update { it + (convId to msg) }
            persistenceGateway.upsertMessageSnapshot(msg)
        }

        fun publishSessionSnapshot(
            snap: ChatMessage,
            isStreaming: Boolean = true,
            clearHint: Boolean = false,
            error: String? = snap.error,
        ) {
            val chars = snap.content.length + snap.reasoning.length
            _activeSessions.update { map ->
                val prevHint = if (clearHint) null else map[convId]?.statusHint
                map + (
                    convId to ActiveStreamSession(
                        conversationId = convId,
                        streamingMessage = snap,
                        charsGenerated = chars,
                        isStreaming = isStreaming,
                        statusHint = prevHint,
                        error = error,
                    )
                    )
            }
        }

        fun maybeUpdateKeepAliveProgress(charCount: Int) {
            val shouldPush = synchronized(streamLock) {
                if (finalized) return@synchronized false
                val now = System.currentTimeMillis()
                if (now - lastKeepAlivePushMs >= KEEP_ALIVE_THROTTLE_MS ||
                    charCount - lastKeepAliveChars >= KEEP_ALIVE_CHAR_STEP
                ) {
                    lastKeepAlivePushMs = now
                    lastKeepAliveChars = charCount
                    true
                } else {
                    false
                }
            }
            if (shouldPush) {
                keepAlive.updateProgress(taskId, keepAliveLabel, charCount)
            }
        }

        fun onChunkAppended(deltaText: String? = null, deltaReasoning: String? = null) {
            var charTotal = 0
            var keepAutoContinueHint = false
            val immediateSnap: ChatMessage? = synchronized(streamLock) {
                val now = System.currentTimeMillis()
                if (!deltaReasoning.isNullOrEmpty()) {
                    if (reasoningStartMs == null) reasoningStartMs = now
                    reasoningBuf.append(deltaReasoning)
                }
                if (!deltaText.isNullOrEmpty()) {
                    if (reasoningStartMs != null && reasoningDurationMs == null) {
                        reasoningDurationMs = (now - reasoningStartMs!!).coerceAtLeast(1000L)
                    }
                    contentBuf.append(deltaText)
                }
                keepAutoContinueHint = activeAutoContinueHint != null
                charTotal = (autoContinuePrefix?.length ?: 0) + contentBuf.length + reasoningBuf.length
                if (lastUiEmitMs == 0L || now - lastUiEmitMs >= UI_EMIT_INTERVAL_MS) {
                    lastUiEmitMs = now
                    uiDirty = false
                    buildSnapshotLocked()
                } else {
                    uiDirty = true
                    null
                }
            }
            maybeUpdateKeepAliveProgress(charTotal)
            if (immediateSnap != null) {
                publishSessionSnapshot(immediateSnap, clearHint = !keepAutoContinueHint)
            }
        }

        fun onRetryScheduled(attempt: Int, maxRetries: Int) {
            val hint = retryHintFormatter(attempt, maxRetries)
            _activeSessions.update { map ->
                val existing = map[convId] ?: return@update map
                map + (convId to existing.copy(statusHint = hint))
            }
        }

        fun onResetBuffersForRetry() {
            val resetSnap = synchronized(streamLock) {
                if (contentBuf.length > bestPartialContent.length) bestPartialContent = contentBuf.toString()
                if (reasoningBuf.length > bestPartialReasoning.length) bestPartialReasoning = reasoningBuf.toString()
                contentBuf.clear()
                reasoningBuf.clear()
                latestUsage = null
                lastUiEmitMs = System.currentTimeMillis()
                uiDirty = false
                buildSnapshotLocked()
            }
            publishSessionSnapshot(resetSnap)
        }

        publishSessionSnapshot(assistantStart, isStreaming = true)
        persistenceGateway.upsertMessageSnapshot(assistantStart)

        val flushTickerJob = scope.launch {
            while (isActive && !isFinalized()) {
                delay(UI_EMIT_INTERVAL_MS)
                val pendingSnap: ChatMessage? = synchronized(streamLock) {
                    if (finalized || !uiDirty) {
                        null
                    } else {
                        lastUiEmitMs = System.currentTimeMillis()
                        uiDirty = false
                        buildSnapshotLocked()
                    }
                }
                if (pendingSnap != null && !isFinalized()) {
                    publishSessionSnapshot(pendingSnap)
                    maybeUpdateKeepAliveProgress(pendingSnap.content.length + pendingSnap.reasoning.length)
                }
                val checkpoint: ChatMessage? = synchronized(streamLock) {
                    if (finalized) {
                        null
                    } else {
                        val now = System.currentTimeMillis()
                        if (now - lastDbFlushMs >= DB_SNAPSHOT_INTERVAL_MS) {
                            lastDbFlushMs = now
                            val snap = buildSnapshotLocked()
                            if (snap.content.isNotEmpty() || snap.reasoning.isNotEmpty()) snap else null
                        } else {
                            null
                        }
                    }
                }
                if (checkpoint != null && !isFinalized()) {
                    persistenceGateway.upsertMessageSnapshot(checkpoint)
                }
            }
        }

        try {
            var activeConv = conv
            var assembledPayload: AssembledChatPayload? = null
            var wireRequest = if (request.overrideMessages != null) {
                OnlineChatCompletionRequestDto(
                    group_id = request.groupId,
                    model = request.modelId,
                    messages = request.overrideMessages,
                    stream = true,
                    temperature = activeConv.params.temperature,
                    top_p = activeConv.params.topP,
                    max_tokens = OutputLengthPolicy.computeEffectiveMaxTokens(
                        params = activeConv.params,
                        mode = activeConv.mode,
                        modelId = request.modelId,
                        modelMeta = request.modelMetaOverride,
                        windowLimit = activeConv.params.contextWindowOverride
                            ?: request.modelMetaOverride?.context_window
                            ?: DirectProtocolCodec.inferChatModelMeta(request.modelId).context_window,
                    ),
                    reasoning_effort = if (activeConv.params.enableReasoning) activeConv.params.reasoningEffort else null,
                    frequency_penalty = activeConv.params.frequencyPenalty,
                    presence_penalty = activeConv.params.presencePenalty,
                    repetition_penalty = activeConv.params.repetitionPenalty,
                    top_k = activeConv.params.topK,
                    min_p = activeConv.params.minP,
                    stop = activeConv.params.stopSequences.map { it.trim() }.filter { it.isNotEmpty() }.take(4).ifEmpty { null },
                    enablePromptCaching = activeConv.params.enablePromptCaching,
                    promptCacheKey = if (activeConv.params.enablePromptCaching) "gugachat_${activeConv.id.take(24)}" else null,
                    assistantPrefill = null,
                )
            } else {
                val rawPrefill = if (!isContinue) activeConv.params.assistantPrefill.trim() else ""
                val prepared = contextGateway.assembleContext(
                    conv = activeConv,
                    msgs = allMsgs,
                    groupId = request.groupId,
                    modelId = request.modelId,
                    modelMetaOverride = request.modelMetaOverride,
                    assistantPrefill = rawPrefill,
                    draftText = request.draftText,
                    mutedRecallKeys = request.mutedRecallKeys,
                )
                assembledPayload = prepared
                activeResolvedPrefill = prepared.resolvedAssistantPrefill
                _lastWaterlineByConv.update { it + (convId to prepared.builtContext) }
                prepared.request
            }

            try {
                completionGateway.streamOnce(
                    request = wireRequest,
                    onTextDelta = { delta -> onChunkAppended(deltaText = delta) },
                    onReasoningDelta = { r -> onChunkAppended(deltaReasoning = r) },
                    onUsageSet = { u -> synchronized(streamLock) { latestUsage = u } },
                    onRetryAttempt = { attempt, maxRetries, _ -> onRetryScheduled(attempt, maxRetries) },
                    onResetForRetry = ::onResetBuffersForRetry,
                )
            } catch (e: ApiException) {
                val isBufEmpty = synchronized(streamLock) { contentBuf.isEmpty() }
                if (e.isContextTooLong && isBufEmpty && request.overrideMessages == null) {
                    toastShower(compactingNoticeProvider(), false)
                    val outcome = contextGateway.compactOnOverflow(
                        conv = activeConv,
                        messages = allMsgs,
                        fallbackGroupId = request.groupId,
                        fallbackModel = request.modelId,
                    ) ?: throw e
                    val freshEpisodes = persistenceGateway.saveCompactionOutcome(activeConv, outcome)
                    activeConv = activeConv.copy(
                        archivedSummary = outcome.archivedSummary,
                        summarizedUntilSeq = outcome.summarizedUntilSeq,
                        updatedAt = System.currentTimeMillis(),
                    )
                    scheduleVectorIndexing(activeConv.id)
                    val rawPrefill = if (!isContinue) activeConv.params.assistantPrefill.trim() else ""
                    val retryPrepared = contextGateway.assembleContext(
                        conv = activeConv,
                        msgs = allMsgs,
                        groupId = request.groupId,
                        modelId = request.modelId,
                        modelMetaOverride = request.modelMetaOverride,
                        episodesOverride = freshEpisodes,
                        assistantPrefill = rawPrefill,
                        draftText = request.draftText,
                        mutedRecallKeys = request.mutedRecallKeys,
                    )
                    assembledPayload = retryPrepared
                    activeResolvedPrefill = retryPrepared.resolvedAssistantPrefill
                    _lastWaterlineByConv.update { it + (convId to retryPrepared.builtContext) }
                    wireRequest = retryPrepared.request
                    completionGateway.streamOnce(
                        request = wireRequest,
                        onTextDelta = { delta -> onChunkAppended(deltaText = delta) },
                        onReasoningDelta = { r -> onChunkAppended(deltaReasoning = r) },
                        onUsageSet = { u -> synchronized(streamLock) { latestUsage = u } },
                        onRetryAttempt = { attempt, maxRetries, _ -> onRetryScheduled(attempt, maxRetries) },
                        onResetForRetry = ::onResetBuffersForRetry,
                    )
                } else {
                    throw e
                }
            }

            // Opt-in silent auto-continue (up to 2 passes) when reply stops below 85% of minOutputChars
            val minOutputChars = OutputLengthPolicy.normalizeMinOutputChars(activeConv.params.minOutputChars)
            if (minOutputChars != null && activeConv.params.autoContinueShortReply && !isContinue) {
                var accumulatedRaw = synchronized(streamLock) { mergeWithPrefill(contentBuf.toString()) }
                var accumulatedReasoning = synchronized(streamLock) { reasoningBuf.toString() }
                var accumulatedUsage = synchronized(streamLock) { latestUsage }
                var actualLen = OutputLengthPolicy.countEffectiveLength(accumulatedRaw, activeConv.mode)
                val triggerThreshold = OutputLengthPolicy.shortReplyThreshold(minOutputChars)
                if (actualLen > 0 && actualLen < triggerThreshold) {
                    val lastUserText = TimelineReconciler.activeMessages(allMsgs)
                        .lastOrNull { it.role == "user" }?.content
                    val isEnglish = OutputLengthPolicy.isEnglishPreference(lastUserText, isAppEnglish())
                    val baseMessages = wireRequest.messages
                    for (pass in 1..OutputLengthPolicy.MAX_AUTO_CONTINUE_PASSES) {
                        if (!coroutineContext.isActive) break
                        val strippedBase = OutputLengthPolicy.stripInternalTagsForMode(accumulatedRaw, activeConv.mode)
                        if (strippedBase.isEmpty()) break
                        val hint = autoContinueHintFormatter(
                            actualLen,
                            minOutputChars,
                            pass,
                            OutputLengthPolicy.MAX_AUTO_CONTINUE_PASSES,
                        )
                        val continueSnap = synchronized(streamLock) {
                            activeResolvedPrefill = null
                            autoContinuePrefix = strippedBase
                            activeAutoContinueHint = hint
                            contentBuf.clear()
                            reasoningBuf.clear()
                            bestPartialContent = ""
                            bestPartialReasoning = ""
                            latestUsage = null
                            buildSnapshotLocked()
                        }
                        _activeSessions.update { map ->
                            val existing = map[convId]
                            val updated = (existing ?: ActiveStreamSession(convId, continueSnap)).copy(
                                streamingMessage = continueSnap,
                                charsGenerated = continueSnap.content.length + continueSnap.reasoning.length,
                                statusHint = hint,
                            )
                            map + (convId to updated)
                        }

                        val nudgeText = OutputLengthPolicy.buildContinueNudge(
                            mode = activeConv.mode,
                            actual = actualLen,
                            target = minOutputChars,
                            isEnglish = isEnglish,
                        )
                        val continueReq = wireRequest.copy(
                            messages = baseMessages + listOf(
                                WireChatMessageDto.text("assistant", strippedBase),
                                WireChatMessageDto.text("user", nudgeText),
                            ),
                            assistantPrefill = null,
                        )
                        try {
                            completionGateway.streamOnce(
                                request = continueReq,
                                onTextDelta = { delta -> onChunkAppended(deltaText = delta) },
                                onReasoningDelta = { r -> onChunkAppended(deltaReasoning = r) },
                                onUsageSet = { u -> synchronized(streamLock) { latestUsage = u } },
                                onRetryAttempt = { attempt, maxRetries, _ -> onRetryScheduled(attempt, maxRetries) },
                                onResetForRetry = ::onResetBuffersForRetry,
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            synchronized(streamLock) {
                                autoContinuePrefix = null
                                activeAutoContinueHint = null
                                contentBuf.clear()
                                contentBuf.append(accumulatedRaw)
                                reasoningBuf.clear()
                                reasoningBuf.append(accumulatedReasoning)
                                latestUsage = accumulatedUsage
                            }
                            break
                        }

                        val (passRaw, passReasoning, passUsage) = synchronized(streamLock) {
                            Triple(contentBuf.toString(), reasoningBuf.toString(), latestUsage)
                        }
                        if (passRaw.isBlank()) {
                            synchronized(streamLock) {
                                autoContinuePrefix = null
                                activeAutoContinueHint = null
                                contentBuf.clear()
                                contentBuf.append(accumulatedRaw)
                                reasoningBuf.clear()
                                reasoningBuf.append(accumulatedReasoning)
                                latestUsage = accumulatedUsage
                            }
                            break
                        }

                        val passDeltaLen = OutputLengthPolicy.countEffectiveLength(passRaw, activeConv.mode)
                        accumulatedRaw = combineContinueText(strippedBase, passRaw)
                        if (passReasoning.isNotBlank()) {
                            accumulatedReasoning = if (accumulatedReasoning.isBlank()) {
                                passReasoning
                            } else {
                                "$accumulatedReasoning\n\n$passReasoning"
                            }
                        }
                        accumulatedUsage = mergePassUsage(accumulatedUsage, passUsage)
                        actualLen = OutputLengthPolicy.countEffectiveLength(accumulatedRaw, activeConv.mode)

                        synchronized(streamLock) {
                            autoContinuePrefix = null
                            activeAutoContinueHint = null
                            contentBuf.clear()
                            contentBuf.append(accumulatedRaw)
                            reasoningBuf.clear()
                            reasoningBuf.append(accumulatedReasoning)
                            latestUsage = accumulatedUsage
                        }
                        if (passDeltaLen < OutputLengthPolicy.MIN_AUTO_CONTINUE_DELTA || actualLen >= triggerThreshold) {
                            break
                        }
                    }
                }
            }

            synchronized(streamLock) { finalized = true }
            withContext(NonCancellable) {
                flushTickerJob.cancelAndJoin()
            }
            val (finalRawContent, finalReasoning, finalUsage) = synchronized(streamLock) {
                if (reasoningStartMs != null && reasoningDurationMs == null) {
                    reasoningDurationMs = (System.currentTimeMillis() - reasoningStartMs!!).coerceAtLeast(1000L)
                }
                val mergedUsage = if (reasoningDurationMs != null) {
                    (latestUsage ?: MessageUsage()).copy(reasoningDurationMs = reasoningDurationMs)
                } else {
                    latestUsage
                }
                val mergedContent = if (isContinue) contentBuf.toString() else mergeWithPrefill(contentBuf.toString())
                Triple(mergedContent, reasoningBuf.toString(), mergedUsage)
            }

            val tracking = assembledPayload?.tracking
            val updatedCal = if (finalUsage != null && tracking != null) {
                val calibratedConv = contextGateway.updateTokenCalibration(activeConv, tracking, finalUsage)
                activeConv = calibratedConv
                calibratedConv.tokenCalibration
            } else {
                null
            }

            val bannerPrefix = endingBannerProvider()
            val (committedConv, committedMsg) = persistenceGateway.finalizeTurnTransaction(
                convId = convId,
                fallbackConv = activeConv,
                assistantTemplate = assistantStart,
                rawContent = finalRawContent,
                reasoning = finalReasoning,
                usage = finalUsage,
                continuePrefixText = request.continuePrefixText,
                worldbookResult = assembledPayload?.worldbookResult,
                updatedTokenCalibration = updatedCal,
                onEndingUnlockedToast = { msg -> toastShower("$bannerPrefix: $msg", false) },
            )
            _lastCommittedMessages.update { it + (convId to committedMsg) }
            clearTransientMutes()
            _turnCommittedEvents.tryEmit(convId)
            schedulePostTurnMaintenance(committedConv)
            if (!isAppForeground()) {
                completionNotifier(convId, committedConv, committedMsg)
            }
        } catch (_: CancellationException) {
            synchronized(streamLock) { finalized = true }
            withContext(NonCancellable) {
                flushTickerJob.cancelAndJoin()
                persistInterruptedMessage(status = "aborted")
            }
        } catch (e: Throwable) {
            synchronized(streamLock) { finalized = true }
            withContext(NonCancellable) {
                flushTickerJob.cancelAndJoin()
            }
            val errMsg = e.message ?: "Generation failed"
            persistInterruptedMessage(status = "error", error = errMsg)
            toastShower(errMsg, true)
        } finally {
            synchronized(streamLock) { finalized = true }
            withContext(NonCancellable) {
                flushTickerJob.cancelAndJoin()
            }
        }
    }

    private fun preservePreviousVariants(
        conv: ChatConversation,
        existingMessage: ChatMessage?,
    ): List<MessageVariant> {
        if (existingMessage == null) return emptyList()
        if (existingMessage.variants.isNotEmpty()) return existingMessage.variants
        if (existingMessage.content.isBlank()) return emptyList()
        return listOf(
            MessageVariant(
                id = UUID.randomUUID().toString(),
                content = existingMessage.content,
                reasoning = existingMessage.reasoning,
                createdAt = existingMessage.createdAt,
                usage = existingMessage.usage,
                model = existingMessage.model,
                rpStateSnapshot = conv.rp?.state,
                rpCastSnapshot = conv.rp?.cast,
                rpChoices = existingMessage.rpChoices,
                novelStatusSnapshot = conv.novel?.currentStatus,
                novelChoices = existingMessage.novelChoices,
                reasoningDurationMs = existingMessage.reasoningDurationMs ?: existingMessage.usage?.reasoningDurationMs,
            ),
        )
    }

    companion object {
        private const val UI_EMIT_INTERVAL_MS = 35L
        private const val DB_SNAPSHOT_INTERVAL_MS = 1000L
        private const val KEEP_ALIVE_THROTTLE_MS = 500L
        private const val KEEP_ALIVE_CHAR_STEP = 120

        internal fun resolveChatModeVariants(
            assistantTemplate: ChatMessage,
            finalContent: String,
            reasoning: String,
            usage: MessageUsage?,
            continuePrefixText: String?,
            now: Long,
        ): List<MessageVariant> {
            if (continuePrefixText == null && assistantTemplate.variants.isEmpty()) {
                return assistantTemplate.variants
            }
            val newVariant = MessageVariant(
                id = UUID.randomUUID().toString(),
                content = finalContent,
                reasoning = reasoning,
                createdAt = now,
                usage = usage,
                model = assistantTemplate.model,
                reasoningDurationMs = usage?.reasoningDurationMs ?: assistantTemplate.reasoningDurationMs,
            )
            return assistantTemplate.variants + newVariant
        }

        fun combineContinueText(prefix: String?, streamed: String): String {
            val cleanPrefix = prefix?.trimEnd().orEmpty()
            val cleanStream = streamed.trimStart()
            return when {
                cleanPrefix.isEmpty() -> streamed
                cleanStream.isEmpty() -> cleanPrefix
                else -> "$cleanPrefix\n\n$cleanStream"
            }
        }

        internal fun mergePassUsage(first: MessageUsage?, second: MessageUsage?): MessageUsage? {
            if (first == null) return second
            if (second == null) return first
            val prompt = second.promptTokens ?: first.promptTokens
            val completion = when {
                first.completionTokens != null && second.completionTokens != null ->
                    first.completionTokens + second.completionTokens
                else -> second.completionTokens ?: first.completionTokens
            }
            val total = when {
                prompt != null && completion != null -> prompt + completion
                first.totalTokens != null && second.totalTokens != null ->
                    first.totalTokens + second.totalTokens
                else -> second.totalTokens ?: first.totalTokens
            }
            val cacheRead = second.cacheReadInputTokens ?: first.cacheReadInputTokens
            return MessageUsage(
                promptTokens = prompt,
                completionTokens = completion,
                totalTokens = total,
                cacheReadInputTokens = cacheRead,
                reasoningDurationMs = second.reasoningDurationMs ?: first.reasoningDurationMs,
            )
        }
    }
}

private class RoomStreamPersistenceGateway(
    private val database: AppDatabase,
) : StreamPersistenceGateway {
    private val chatDao = database.chatDao()

    override suspend fun getMessages(convId: String): List<ChatMessage> =
        chatDao.getMessagesForConversation(convId).map { it.toDomain() }

    override suspend fun upsertMessageSnapshot(msg: ChatMessage) {
        chatDao.upsertMessage(msg.toEntity())
    }

    override suspend fun saveCompactionOutcome(
        conv: ChatConversation,
        outcome: CompactionOutcome,
    ): List<MemoryEpisode> {
        val updatedConv = conv.copy(
            archivedSummary = outcome.archivedSummary,
            summarizedUntilSeq = outcome.summarizedUntilSeq,
            updatedAt = System.currentTimeMillis(),
        )
        database.withTransaction {
            chatDao.upsertConversation(updatedConv.toEntity())
            if (outcome.newEpisodes.isNotEmpty()) {
                chatDao.upsertMemoryEpisodes(outcome.newEpisodes.map { it.toEntity() })
            } else {
                outcome.newEpisode?.let { chatDao.upsertMemoryEpisode(it.toEntity()) }
            }
        }
        return chatDao.getMemoryEpisodesForConversation(conv.id).map { it.toDomain() }
    }

    override suspend fun finalizeTurnTransaction(
        convId: String,
        fallbackConv: ChatConversation,
        assistantTemplate: ChatMessage,
        rawContent: String,
        reasoning: String,
        usage: MessageUsage?,
        continuePrefixText: String?,
        worldbookResult: WorldbookEvalResult?,
        updatedTokenCalibration: Double?,
        onEndingUnlockedToast: ((String) -> Unit)?,
    ): Pair<ChatConversation, ChatMessage> {
        var unlockedBannerText: String? = null
        val result = database.withTransaction {
            // Read FRESH conversation & lore strictly scoped by convId to eliminate cross-session bleed!
            val freshDbConv = chatDao.getConversationById(convId)?.toDomain() ?: fallbackConv
            val calibratedConv = if (updatedTokenCalibration != null) {
                freshDbConv.copy(tokenCalibration = updatedTokenCalibration)
            } else {
                freshDbConv
            }
            var nextConv = if (worldbookResult != null) {
                calibratedConv.copy(
                    loreTimedStatesJson = ChatContextAssembler.encodeLoreTimedStates(worldbookResult.updatedTimedStates),
                )
            } else {
                calibratedConv
            }

            var finalContent = if (continuePrefixText != null) {
                ChatStreamManager.combineContinueText(continuePrefixText, rawContent)
            } else {
                rawContent
            }
            var rpChoices: List<RpChoice> = emptyList()
            var novelChoices: List<String> = emptyList()
            var updatedVariants = assistantTemplate.variants
            val now = System.currentTimeMillis()

            if (nextConv.mode == ConversationMode.novel && nextConv.novel != null) {
                val existingLore = chatDao.getNovelLoreForConversation(convId).map { it.toDomain() }
                val outcome = NovelEngine.parseNovelTurnResponse(
                    rawText = rawContent,
                    conversationId = convId,
                    turnSeq = assistantTemplate.seq,
                    existingLore = existingLore,
                )
                finalContent = if (continuePrefixText != null) {
                    ChatStreamManager.combineContinueText(continuePrefixText, outcome.cleanProse)
                } else {
                    outcome.cleanProse
                }
                novelChoices = if (continuePrefixText != null && outcome.choices.isEmpty()) {
                    assistantTemplate.novelChoices
                } else {
                    outcome.choices
                }
                if (outcome.loreUpserts.isNotEmpty()) {
                    chatDao.upsertNovelLoreList(outcome.loreUpserts.map { it.toEntity() })
                }
                val nextStatus = outcome.statusHud ?: nextConv.novel.currentStatus
                var novelCfg = nextConv.novel.copy(
                    currentStatus = nextStatus,
                    pendingChoices = novelChoices,
                )
                val currentChapters = chatDao.getNovelChaptersForConversation(convId).map { it.toDomain() }
                val activeChapter = currentChapters.firstOrNull { it.id == novelCfg.activeChapterId }
                    ?: currentChapters.maxByOrNull { it.order }
                if (activeChapter != null && outcome.chapterEndSummary != null && novelCfg.autoAdvanceChapter) {
                    chatDao.upsertNovelChapter(
                        activeChapter.copy(
                            status = "done",
                            summary = outcome.chapterEndSummary,
                            endSeq = assistantTemplate.seq,
                            updatedAt = now,
                        ).toEntity(),
                    )
                    val nextOrder = (currentChapters.maxOfOrNull { it.order } ?: 0) + 1
                    val nextChap = NovelChapter(
                        id = UUID.randomUUID().toString(),
                        conversationId = convId,
                        order = nextOrder,
                        title = outcome.suggestedNextChapterTitle ?: "第${nextOrder}章",
                        status = "writing",
                        startSeq = assistantTemplate.seq + 1,
                        createdAt = now,
                        updatedAt = now,
                    )
                    chatDao.upsertNovelChapter(nextChap.toEntity())
                    novelCfg = novelCfg.copy(activeChapterId = nextChap.id)
                }
                nextConv = nextConv.copy(novel = novelCfg)
                val newVariant = MessageVariant(
                    id = UUID.randomUUID().toString(),
                    content = finalContent,
                    reasoning = reasoning,
                    createdAt = now,
                    usage = usage,
                    model = assistantTemplate.model,
                    novelStatusSnapshot = nextStatus,
                    novelChoices = novelChoices,
                    reasoningDurationMs = usage?.reasoningDurationMs,
                )
                updatedVariants = assistantTemplate.variants + newVariant
            } else if (nextConv.mode == ConversationMode.rp && nextConv.rp != null) {
                val rpCfg = nextConv.rp
                val outcome = RpEngine.parseRpTurnResponse(
                    rawText = rawContent,
                    currentState = rpCfg.state,
                    currentCast = rpCfg.cast,
                    conversationId = convId,
                    turnSeq = assistantTemplate.seq,
                )
                finalContent = if (continuePrefixText != null) {
                    ChatStreamManager.combineContinueText(continuePrefixText, outcome.cleanNarrative)
                } else {
                    outcome.cleanNarrative
                }
                rpChoices = if (continuePrefixText != null && outcome.choices.isEmpty()) {
                    assistantTemplate.rpChoices
                } else {
                    outcome.choices
                }
                if (outcome.ledgerUpserts.isNotEmpty()) {
                    chatDao.upsertMemoryLedgerList(outcome.ledgerUpserts.map { it.toEntity() })
                }
                val finalState = if (outcome.unlockedEnding != null &&
                    outcome.updatedState.unlockedEndings.none {
                        it.title.equals(outcome.unlockedEnding.title, ignoreCase = true) &&
                            it.code.equals(outcome.unlockedEnding.code, ignoreCase = true)
                    }
                ) {
                    outcome.updatedState.copy(unlockedEndings = outcome.updatedState.unlockedEndings + outcome.unlockedEnding)
                } else {
                    outcome.updatedState
                }
                val nextRp = rpCfg.copy(
                    state = finalState,
                    cast = outcome.updatedCast,
                    pendingChoices = rpChoices,
                )
                nextConv = nextConv.copy(rp = nextRp)
                val resolvedSpeaker = outcome.speakerName
                    ?: (if (continuePrefixText != null) assistantTemplate.activeVariant()?.rpSpeakerName else null)
                    ?: outcome.updatedCast.firstOrNull { !it.isPlayer && it.inScene }?.name
                    ?: outcome.updatedCast.firstOrNull { !it.isPlayer }?.name
                val newVariant = MessageVariant(
                    id = UUID.randomUUID().toString(),
                    content = finalContent,
                    reasoning = reasoning,
                    createdAt = now,
                    usage = usage,
                    model = assistantTemplate.model,
                    rpStateSnapshot = finalState,
                    rpCastSnapshot = outcome.updatedCast,
                    rpChoices = rpChoices,
                    rpDeltas = outcome.turnDeltas,
                    rpSpeakerName = resolvedSpeaker,
                    rpEndingUnlocked = outcome.unlockedEnding,
                    reasoningDurationMs = usage?.reasoningDurationMs,
                )
                updatedVariants = assistantTemplate.variants + newVariant
                outcome.unlockedEnding?.let { ending ->
                    unlockedBannerText = "[${ending.code}] ${ending.title}"
                }
            } else if (nextConv.mode == ConversationMode.chat) {
                updatedVariants = ChatStreamManager.resolveChatModeVariants(
                    assistantTemplate = assistantTemplate,
                    finalContent = finalContent,
                    reasoning = reasoning,
                    usage = usage,
                    continuePrefixText = continuePrefixText,
                    now = now,
                )
            }

            val finalMsg = assistantTemplate.copy(
                content = finalContent,
                reasoning = reasoning,
                reasoningDurationMs = usage?.reasoningDurationMs,
                usage = usage,
                rpChoices = rpChoices,
                novelChoices = novelChoices,
                status = "done",
                error = null,
                tokenEstimate = ContextBuilder.estimateMessageTokens(finalContent),
                variants = updatedVariants,
                activeVariantIndex = if (updatedVariants.isNotEmpty()) updatedVariants.lastIndex else 0,
            )
            val committedConv = nextConv.copy(updatedAt = now)
            chatDao.upsertMessage(finalMsg.toEntity())
            chatDao.upsertConversation(committedConv.toEntity())

            if (committedConv.mode == ConversationMode.novel) {
                val chapters = chatDao.getNovelChaptersForConversation(convId).map { it.toDomain() }
                if (chapters.isNotEmpty()) {
                    val msgs = chatDao.getMessagesForConversation(convId).map { it.toDomain() }
                    val recalculated = NovelEngine.recalculateChapterWordCounts(chapters, msgs)
                    val changed = recalculated.filterIndexed { idx, ch -> ch != chapters[idx] }
                    if (changed.isNotEmpty()) {
                        chatDao.upsertNovelChapters(changed.map { it.copy(updatedAt = now).toEntity() })
                    }
                }
            }
            committedConv to finalMsg
        }
        unlockedBannerText?.let { onEndingUnlockedToast?.invoke(it) }
        return result
    }

    override suspend fun abortOrphanStreamingMessages() {
        chatDao.abortOrphanStreamingMessages()
    }
}

private class BackgroundTurnMaintenance(
    private val scope: CoroutineScope,
    private val database: AppDatabase,
    private val onlineChatApi: OnlineChatApi,
    private val retrievalCoordinator: RetrievalCoordinator,
) {
    private val chatDao = database.chatDao()
    private val userMemoryDao = database.userMemoryDao()

    fun scheduleIfEnabled(conv: ChatConversation) {
        val convId = conv.id
        if (conv.mode == ConversationMode.novel || conv.mode == ConversationMode.rp) {
            scheduleVectorIndexing(convId)
        }
        val gid = conv.groupId ?: return
        val model = conv.model?.takeIf { it.isNotBlank() } ?: return
        if (
            conv.mode == ConversationMode.chat &&
            conv.characterCardId.isNullOrBlank() &&
            conv.params.enableAutoMemory &&
            conv.params.enableAutoMemoryExtract &&
            activeMemoryExtractions.add(convId)
        ) {
            scope.launch(Dispatchers.IO) {
                try {
                    val msgs = TimelineReconciler.activeMessages(chatDao.getMessagesForConversation(convId).map { it.toDomain() })
                    if (msgs.size < 6 || msgs.size % 6 != 0) return@launch
                    val existing = userMemoryDao.getAll().map { it.toDomain() }
                    val prompt = MemoryExtractor.buildMemoryExtractionMessages(existing, msgs)
                    val res = onlineChatApi.completeOnce(
                        OnlineChatCompletionRequestDto(gid, model, prompt, stream = false, temperature = 0.2, max_tokens = 500),
                    )
                    val extracted = MemoryExtractor.parseExtractedMemories(res.content)
                    if (extracted.isNotEmpty()) {
                        val anyAdded = database.withTransaction {
                            val freshExisting = userMemoryDao.getAll().map { it.toDomain() }
                            val (merged, added) = MemoryExtractor.mergeExtractedMemories(freshExisting, extracted)
                            if (added > 0) {
                                userMemoryDao.upsertAll(merged.map { it.toEntity() })
                                true
                            } else {
                                false
                            }
                        }
                        if (anyAdded) {
                            scheduleVectorIndexing(convId)
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                } finally {
                    activeMemoryExtractions.remove(convId)
                }
            }
        }
        if (conv.params.enableAutoConsolidate && activeConsolidations.add(convId)) {
            scope.launch(Dispatchers.IO) {
                try {
                    try {
                        val msgs = TimelineReconciler.activeMessages(chatDao.getMessagesForConversation(convId).map { it.toDomain() })
                        val eps = chatDao.getMemoryEpisodesForConversation(convId).map { it.toDomain() }
                        val batch = EpisodeConsolidator.findNextMessagesBatch(msgs, eps)
                        var changed = false
                        if (batch != null) {
                            val prompt = EpisodeConsolidator.buildEpisodeConsolidationPrompt(conv.title, batch)
                            val res = onlineChatApi.completeOnce(
                                OnlineChatCompletionRequestDto(gid, model, prompt, stream = false, temperature = 0.25, max_tokens = 600),
                            )
                            val newEp = EpisodeConsolidator.parseConsolidationResponse(
                                raw = res.content,
                                conversationId = convId,
                                fromSeq = batch.fromSeq,
                                toSeq = batch.toSeq,
                                level = 1,
                            )
                            chatDao.upsertMemoryEpisode(newEp.toEntity())
                            changed = true
                        }
                        val updatedEps = if (changed) {
                            chatDao.getMemoryEpisodesForConversation(convId).map { it.toDomain() }
                        } else {
                            eps
                        }
                        val arcCandidates = EpisodeConsolidator.findEpisodesForArcRollup(updatedEps)
                        if (arcCandidates.isNotEmpty()) {
                            val rollupPrompt = EpisodeConsolidator.buildRollupPrompt(arcCandidates, targetLevel = 2)
                            val res = onlineChatApi.completeOnce(
                                OnlineChatCompletionRequestDto(gid, model, rollupPrompt, stream = false, temperature = 0.25, max_tokens = 650),
                            )
                            val arcEp = EpisodeConsolidator.parseConsolidationResponse(
                                raw = res.content,
                                conversationId = convId,
                                fromSeq = arcCandidates.first().fromSeq,
                                toSeq = arcCandidates.last().toSeq,
                                level = 2,
                            )
                            chatDao.upsertMemoryEpisode(arcEp.toEntity())
                            changed = true
                        }
                        if (changed) {
                            scheduleVectorIndexing(convId)
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                    }
                } finally {
                    activeConsolidations.remove(convId)
                }
            }
        }
    }

    private fun scheduleVectorIndexing(convId: String) {
        retrievalCoordinator.scheduleConversationIndexingFromDb(
            scope = scope,
            database = database,
            conversationId = convId,
        )
    }

    companion object {
        private val activeConsolidations: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val activeMemoryExtractions: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }
}
