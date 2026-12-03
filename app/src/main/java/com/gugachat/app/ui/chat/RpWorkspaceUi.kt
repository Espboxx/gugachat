package com.gugachat.app.ui.chat

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.gugachat.app.core.i18n.AppLanguage
import com.gugachat.app.core.i18n.LocalAppStrings
import com.gugachat.app.core.theme.GuInlineStepper
import com.gugachat.app.core.theme.GuMetaText
import com.gugachat.app.core.theme.GuModelAvatar
import com.gugachat.app.core.theme.LocalAppShellController
import com.gugachat.app.core.theme.LocalAppTheme
import com.gugachat.app.domain.chat.ChatAttachmentMeta
import com.gugachat.app.domain.chat.ChatMessage
import com.gugachat.app.domain.chat.ContextWaterlineSummary
import com.gugachat.app.domain.chat.ConversationMode
import com.gugachat.app.domain.chat.FileInjectMode
import com.gugachat.app.domain.chat.NovelInputKind
import com.gugachat.app.domain.chat.RpChoice
import com.gugachat.app.domain.chat.RpConfig
import com.gugachat.app.domain.chat.RpDiceRoll
import com.gugachat.app.domain.chat.RpEngine
import com.gugachat.app.domain.chat.RpInputKind
import com.gugachat.app.domain.chat.TimelineReconciler
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RpWorkspaceScreen(
    rp: RpConfig,
    messages: List<ChatMessage>,
    waterline: ContextWaterlineSummary,
    selectedModelId: String?,
    activeModelFreeQuota: Boolean,
    selectedGroupLabel: String,
    memoryEnabled: Boolean,
    enableReasoning: Boolean,
    supportsVision: Boolean,
    draftText: String,
    draftAttachments: List<ChatAttachmentMeta>,
    attachmentsById: Map<String, ChatAttachmentMeta> = emptyMap(),
    isImportingAttachment: Boolean = false,
    draftRpKind: RpInputKind,
    draftDiceRoll: RpDiceRoll?,
    isStreaming: Boolean,
    streamingStatusHint: String?,
    isRefreshingChoices: Boolean,
    isImpersonating: Boolean,
    attachmentPathResolver: (String) -> File,
    onOpenDrawer: () -> Unit,
    onOpenModelSheet: () -> Unit,
    onOpenMoreMenu: () -> Unit,
    moreMenuContent: @Composable () -> Unit,
    activeGreetingVariants: List<String> = emptyList(),
    greetingActions: RpGreetingActions? = null,
    onOpenStudio: (Int) -> Unit,
    onQuickSave: () -> Unit,
    onUpdateAuthorNote: (String) -> Unit,
    onStarterPrompt: (String) -> Unit,
    onSelectChoice: (RpChoice, Boolean) -> Unit,
    onRefreshChoices: () -> Unit,
    onContinue: () -> Unit,
    onRegenerate: (String) -> Unit,
    onEditUserMessage: (String, String) -> Unit,
    onEditAssistantMessage: (String, String) -> Unit,
    onBranchFromMessage: (String) -> Unit,
    onDeleteMessage: (String) -> Unit,
    onSwitchVariant: (String, Int) -> Unit,
    onFrontendAction: (String) -> Unit,
    onFrontendFillInput: (String) -> Unit,
    onFrontendSetFlag: (String, String) -> Unit,
    onFrontendAdjustAffinity: (String, Int) -> Unit,
    onDraftChange: (String) -> Unit,
    onSelectRpKind: (RpInputKind) -> Unit,
    onToggleReasoning: () -> Unit,
    onToggleMemory: () -> Unit,
    onPickImage: () -> Unit,
    onTakePhoto: () -> Unit = {},
    onPickFile: () -> Unit = {},
    onRemoveAttachment: (String) -> Unit,
    onUpdateAttachmentInjectMode: (String, FileInjectMode) -> Unit = { _, _ -> },
    onReadAttachmentText: (suspend (String) -> String?)? = null,
    onOpenDiceDialog: () -> Unit,
    onClearDiceRoll: () -> Unit,
    onOpenRecallInspector: () -> Unit,
    onOpenContextSettings: () -> Unit = onOpenRecallInspector,
    onImpersonate: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onToast: (String) -> Unit,
    onUpdateSentAttachmentInjectMode: ((String, FileInjectMode) -> Unit)? = null,
    minOutputChars: Int? = null,
    autoContinueShortReply: Boolean = false,
) {
    val strings = LocalAppStrings.current
    val theme = LocalAppTheme.current
    val c = theme.colors
    val shellController = LocalAppShellController.current
    val isZh = strings.language == AppLanguage.ZH

    val rpAccent = remember(rp.visualTheme.accentHex, c.accent) {
        resolveRpAccent(rp.visualTheme.accentHex, c.accent)
    }

    var showQuickPopover by remember { mutableStateOf(false) }
    var showCustomStatusPopover by remember { mutableStateOf(false) }
    var showGreetingPicker by remember { mutableStateOf(false) }
    var streamScrollHide by remember(rp.title) { mutableStateOf(false) }

    val activeMsgs = remember(messages) { TimelineReconciler.activeMessages(messages) }
    val activeUserTurnCount = remember(activeMsgs) { activeMsgs.count { it.role == "user" } }
    val seq1GreetingMsg = remember(activeMsgs) {
        activeMsgs.firstOrNull { it.role == "assistant" && it.seq == 1 }
    }
    val greetingPreviews = remember(seq1GreetingMsg?.variants, activeGreetingVariants) {
        if (seq1GreetingMsg == null) {
            emptyList()
        } else {
            val fromMsg = seq1GreetingMsg.variants.map { it.content }.filter { it.isNotBlank() }
            if (fromMsg.size > 1) fromMsg else activeGreetingVariants
        }
    }
    val activeGreetingIdx = (seq1GreetingMsg?.activeVariantIndex ?: 0)
        .coerceIn(0, (greetingPreviews.size - 1).coerceAtLeast(0))
    val showGreetingPill = seq1GreetingMsg != null &&
        activeUserTurnCount == 0 &&
        greetingPreviews.size > 1 &&
        !isStreaming

    if (showGreetingPicker && greetingPreviews.size > 1) {
        RpGreetingPickerSheet(
            greetings = greetingPreviews,
            activeIndex = activeGreetingIdx,
            onSelect = { idx ->
                showGreetingPicker = false
                if (greetingActions != null) {
                    greetingActions.onSelectGreetingVariant(idx)
                } else if (seq1GreetingMsg != null) {
                    onSwitchVariant(seq1GreetingMsg.id, idx)
                }
            },
            onDismiss = { showGreetingPicker = false },
        )
    }

    val hasCustomStatusWidget = rp.visualTheme.showCustomStatusWidget && rp.visualTheme.customStatusHtml.isNotBlank()

    // Sync global bottom bar visibility with reading scroll & overlay states
    LaunchedEffect(
        showQuickPopover,
        showCustomStatusPopover,
        streamScrollHide,
    ) {
        shellController.setScrollHideBottomBar(
            showQuickPopover ||
                showCustomStatusPopover ||
                streamScrollHide,
        )
    }
    DisposableEffect(Unit) {
        onDispose {
            shellController.setScrollHideBottomBar(false)
        }
    }

    val streamNestedScroll = rememberScrollHideBottomBarConnection(
        enabled = messages.isNotEmpty(),
        isHidden = streamScrollHide,
        onHiddenChange = { streamScrollHide = it },
        hideThresholdPx = 36f,
        revealThresholdPx = 36f,
        topRevealAvailablePx = 16f,
        usePreScroll = true,
    )

    BackHandler(enabled = showQuickPopover || showCustomStatusPopover) {
        when {
            showQuickPopover -> showQuickPopover = false
            showCustomStatusPopover -> showCustomStatusPopover = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(c.page),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            RpSingleRowGameTopHud(
                rp = rp,
                isZh = isZh,
                rpAccent = rpAccent,
                isQuickPopoverOpen = showQuickPopover,
                onOpenDrawer = onOpenDrawer,
                onToggleQuickPopover = {
                    showCustomStatusPopover = false
                    showQuickPopover = !showQuickPopover
                },
                onOpenStudio = {
                    showQuickPopover = false
                    onOpenStudio(0)
                },
                onOpenMoreMenu = {
                    showQuickPopover = false
                    onOpenMoreMenu()
                },
                moreMenuContent = moreMenuContent,
            )

            // Dedicated non-overlapping strip for Greeting Switcher & Custom HTML Status toggle
            if (showGreetingPill || hasCustomStatusWidget) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    if (showGreetingPill) {
                        Surface(
                            onClick = { showGreetingPicker = true },
                            color = if (theme.isDark) c.surfaceElevated else c.surface,
                            border = BorderStroke(0.8.dp, rpAccent.copy(alpha = 0.55f)),
                            shape = RoundedCornerShape(999.dp),
                            shadowElevation = if (theme.isDark) 2.dp else 1.dp,
                        ) {
                            Text(
                                text = if (isZh) {
                                    "🎭 换开场 ${activeGreetingIdx + 1}/${greetingPreviews.size} ▾"
                                } else {
                                    "🎭 Greeting ${activeGreetingIdx + 1}/${greetingPreviews.size} ▾"
                                },
                                color = c.ink,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                            )
                        }
                    } else {
                        Spacer(Modifier.width(1.dp))
                    }

                    if (hasCustomStatusWidget) {
                        Surface(
                            onClick = {
                                showQuickPopover = false
                                showCustomStatusPopover = !showCustomStatusPopover
                            },
                            shape = RoundedCornerShape(999.dp),
                            color = if (showCustomStatusPopover) {
                                rpAccent.copy(alpha = if (theme.isDark) 0.22f else 0.14f)
                            } else if (theme.isDark) {
                                c.surfaceElevated
                            } else {
                                c.surface
                            },
                            border = BorderStroke(
                                0.8.dp,
                                if (showCustomStatusPopover) rpAccent.copy(alpha = 0.72f) else c.border,
                            ),
                            shadowElevation = if (theme.isDark) 2.dp else 1.dp,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Analytics,
                                    contentDescription = null,
                                    tint = rpAccent,
                                    modifier = Modifier.size(13.dp),
                                )
                                Text(
                                    text = if (isZh) "状态面板" else "Status",
                                    color = c.ink,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Icon(
                                    imageVector = if (showCustomStatusPopover) {
                                        Icons.Default.KeyboardArrowUp
                                    } else {
                                        Icons.Default.KeyboardArrowDown
                                    },
                                    contentDescription = null,
                                    tint = c.muted,
                                    modifier = Modifier.size(13.dp),
                                )
                            }
                        }
                    }
                }
            }

            // Story Stream Area (Wrapped in Box for zero-push floating status popover overlay)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .nestedScroll(streamNestedScroll),
                ) {
                    ChatMessageList(
                        mode = ConversationMode.rp,
                        messages = messages,
                        waterline = waterline,
                        hasModelSelected = !selectedModelId.isNullOrBlank(),
                        selectedModelLabel = selectedModelId.orEmpty(),
                        selectedGroupLabel = selectedGroupLabel,
                        memoryEnabled = memoryEnabled,
                        rpConfig = rp,
                        novelConfig = null,
                        novelChapters = emptyList(),
                        isStreaming = isStreaming,
                        streamingStatusHint = streamingStatusHint,
                        isRefreshingChoices = isRefreshingChoices,
                        attachmentPathResolver = attachmentPathResolver,
                        attachmentsById = attachmentsById,
                        onReadAttachmentText = onReadAttachmentText,
                        onOpenModelSheet = onOpenModelSheet,
                        onStarterPrompt = onStarterPrompt,
                        onSelectNovelChoice = {},
                        onRefreshNovelChoices = {},
                        onContinueNovel = {},
                        onOpenNovelStudio = {},
                        onSelectRpChoice = onSelectChoice,
                        onRefreshRpChoices = onRefreshChoices,
                        onContinueRp = onContinue,
                        onRegenerate = onRegenerate,
                        onEditUserMessage = onEditUserMessage,
                        onEditAssistantMessage = onEditAssistantMessage,
                        onBranchFromMessage = onBranchFromMessage,
                        onDeleteMessage = onDeleteMessage,
                        onSwitchVariant = onSwitchVariant,
                        onToast = onToast,
                        onFrontendAction = onFrontendAction,
                        onFrontendFillInput = onFrontendFillInput,
                        onFrontendSetFlag = onFrontendSetFlag,
                        onFrontendAdjustAffinity = onFrontendAdjustAffinity,
                        onUpdateSentAttachmentInjectMode = onUpdateSentAttachmentInjectMode,
                        minOutputChars = minOutputChars,
                        autoContinueShortReply = autoContinueShortReply,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                // Tamed Custom HTML Status Widget Overlay Popover
                if (hasCustomStatusWidget) {
                    if (showCustomStatusPopover) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = if (theme.isDark) 0.45f else 0.22f))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) { showCustomStatusPopover = false },
                        )
                    }

                    androidx.compose.animation.AnimatedVisibility(
                        visible = showCustomStatusPopover,
                        enter = fadeIn() + slideInVertically { -it / 4 },
                        exit = fadeOut() + slideOutVertically { -it / 4 },
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 6.dp, start = 12.dp, end = 12.dp)
                            .zIndex(8f),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = c.surface,
                            border = BorderStroke(theme.borderWidth.coerceAtLeast(0.8.dp), c.border),
                            shadowElevation = if (theme.isDark) 8.dp else 6.dp,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 260.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(8.dp),
                            ) {
                                RpHtmlCardSandbox(
                                    htmlFragment = rp.visualTheme.customStatusHtml,
                                    rp = rp,
                                    customCss = rp.visualTheme.customCss,
                                    minHeightDp = 52,
                                    maxHeightDp = 240,
                                    onFrontendAction = { act ->
                                        showCustomStatusPopover = false
                                        onFrontendAction(act)
                                    },
                                    onFrontendFillInput = { txt ->
                                        showCustomStatusPopover = false
                                        onFrontendFillInput(txt)
                                    },
                                    onFrontendSetFlag = onFrontendSetFlag,
                                    onFrontendAdjustAffinity = onFrontendAdjustAffinity,
                                )
                            }
                        }
                    }
                }
            }

            ChatComposerBar(
                mode = ConversationMode.rp,
                draftText = draftText,
                draftAttachments = draftAttachments,
                draftNovelKind = NovelInputKind.director,
                draftRpKind = draftRpKind,
                draftDiceRoll = draftDiceRoll,
                waterline = waterline,
                enableReasoning = enableReasoning,
                enableAutoMemory = memoryEnabled,
                isStreaming = isStreaming,
                supportsVision = supportsVision,
                isImportingAttachment = isImportingAttachment,
                onDraftChange = onDraftChange,
                onSelectNovelKind = {},
                onSelectRpKind = onSelectRpKind,
                onToggleReasoning = onToggleReasoning,
                onToggleMemory = onToggleMemory,
                onPickImage = onPickImage,
                onTakePhoto = onTakePhoto,
                onPickFile = onPickFile,
                onRemoveAttachment = onRemoveAttachment,
                onUpdateAttachmentInjectMode = onUpdateAttachmentInjectMode,
                onReadAttachmentText = onReadAttachmentText,
                onOpenModelSheet = onOpenModelSheet,
                onToast = onToast,
                onOpenDiceDialog = onOpenDiceDialog,
                onClearDiceRoll = onClearDiceRoll,
                onOpenRecallInspector = onOpenRecallInspector,
                onOpenContextSettings = onOpenContextSettings,
                onSend = onSend,
                onStop = onStop,
                isImpersonating = isImpersonating,
                onImpersonate = onImpersonate,
                onContinueRp = onContinue,
            )
        }

        // Quick-Control Overlay Popover (Box Overlay above content, NEVER pushes content down!)
        if (showQuickPopover) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = if (theme.isDark) 0.54f else 0.28f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { showQuickPopover = false }
                    .zIndex(12f),
            )
        }

        AnimatedVisibility(
            visible = showQuickPopover,
            enter = fadeIn() + slideInVertically { -it / 5 },
            exit = fadeOut() + slideOutVertically { -it / 5 },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(top = 52.dp, start = 10.dp, end = 10.dp, bottom = 12.dp)
                .zIndex(13f),
        ) {
            RpQuickControlOverlayPopover(
                rp = rp,
                isZh = isZh,
                rpAccent = rpAccent,
                selectedModelId = selectedModelId,
                activeModelFreeQuota = activeModelFreeQuota,
                triggeredLoreCount = waterline.triggeredLoreIds.size,
                onAdjustAffinity = onFrontendAdjustAffinity,
                onJumpToStateTab = {
                    showQuickPopover = false
                    onOpenStudio(1)
                    onToast(
                        if (isZh) "已在手账「状态」中打开数值微调" else "Opened State panel to adjust vitals",
                    )
                },
                onOpenModelSheet = {
                    showQuickPopover = false
                    onOpenModelSheet()
                },
                onUpdateAuthorNote = { note ->
                    onUpdateAuthorNote(note)
                    onToast(if (isZh) "已更新导演备注" else "Director note saved")
                },
                onQuickSave = {
                    showQuickPopover = false
                    onQuickSave()
                },
                onOpenFullStudio = {
                    showQuickPopover = false
                    onOpenStudio(0)
                },
                onDismiss = { showQuickPopover = false },
            )
        }
    }
}

@Composable
private fun RpSingleRowGameTopHud(
    rp: RpConfig,
    isZh: Boolean,
    rpAccent: Color,
    isQuickPopoverOpen: Boolean,
    onOpenDrawer: () -> Unit,
    onToggleQuickPopover: () -> Unit,
    onOpenStudio: () -> Unit,
    onOpenMoreMenu: () -> Unit,
    moreMenuContent: @Composable () -> Unit,
) {
    val strings = LocalAppStrings.current
    val theme = LocalAppTheme.current
    val c = theme.colors
    val centerCapsuleLabel = remember(
        rp.state.actNumber,
        rp.state.chapterTitle,
        rp.state.scene,
        rp.state.hp,
        isZh,
    ) {
        val actPart = if (isZh) "第${rp.state.actNumber}幕" else "Act ${rp.state.actNumber}"
        val scenePart = rp.state.scene.trim().ifBlank { rp.state.chapterTitle.trim() }
        if (scenePart.isNotEmpty()) {
            "$actPart · $scenePart · ♥${rp.state.hp}"
        } else {
            "$actPart · ♥${rp.state.hp}"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.awning)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Left: [☰]
            RpHudIconPill(
                icon = Icons.Default.Menu,
                contentDescription = strings.chat.sessions,
                accentColor = rpAccent,
                onClick = onOpenDrawer,
            )

            // Center: Clickable Capsule `第X幕 · 场景名 · ♥HP ▾`
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart,
            ) {
                Surface(
                    onClick = onToggleQuickPopover,
                    shape = RoundedCornerShape(999.dp),
                    color = if (isQuickPopoverOpen) {
                        rpAccent.copy(alpha = if (theme.isDark) 0.20f else 0.13f)
                    } else if (theme.isDark) {
                        c.surfaceSoft
                    } else {
                        c.surface
                    },
                    border = BorderStroke(
                        width = theme.borderWidth.coerceAtLeast(0.7.dp),
                        color = if (isQuickPopoverOpen) rpAccent.copy(alpha = 0.72f) else c.border,
                    ),
                    modifier = Modifier.heightIn(min = 32.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.5.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = null,
                            tint = rpAccent,
                            modifier = Modifier.size(12.5.dp),
                        )
                        Text(
                            text = centerCapsuleLabel,
                            color = c.ink,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Icon(
                            imageVector = if (isQuickPopoverOpen) {
                                Icons.Default.KeyboardArrowUp
                            } else {
                                Icons.Default.KeyboardArrowDown
                            },
                            contentDescription = null,
                            tint = if (isQuickPopoverOpen) rpAccent else c.muted,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }

            // Right: [🎛 工坊], [⋮]
            RpHudIconPill(
                icon = Icons.Default.Tune,
                contentDescription = strings.rp.studioBtn,
                accent = true,
                accentColor = rpAccent,
                onClick = onOpenStudio,
            )
            Box {
                RpHudIconPill(
                    icon = Icons.Default.MoreVert,
                    contentDescription = strings.chat.moreActions,
                    accentColor = rpAccent,
                    onClick = onOpenMoreMenu,
                )
                moreMenuContent()
            }
        }
        HorizontalDivider(
            thickness = theme.borderWidth,
            color = c.border.copy(alpha = 0.72f),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RpQuickControlOverlayPopover(
    rp: RpConfig,
    isZh: Boolean,
    rpAccent: Color,
    selectedModelId: String?,
    activeModelFreeQuota: Boolean,
    triggeredLoreCount: Int,
    onAdjustAffinity: (npcName: String, delta: Int) -> Unit,
    onJumpToStateTab: () -> Unit,
    onOpenModelSheet: () -> Unit,
    onUpdateAuthorNote: (String) -> Unit,
    onQuickSave: () -> Unit,
    onOpenFullStudio: () -> Unit,
    onDismiss: () -> Unit,
) {
    val strings = LocalAppStrings.current
    val theme = LocalAppTheme.current
    val c = theme.colors
    var noteDraft by remember(rp.authorNote) { mutableStateOf(rp.authorNote) }
    val castOrdered = remember(rp.cast) {
        val npcs = rp.cast.filter { !it.isPlayer }
        npcs.sortedByDescending { it.inScene }
    }
    val envSummary = remember(rp.state.scene, rp.state.time, rp.state.weather, rp.state.mood) {
        listOf(rp.state.scene, rp.state.time, rp.state.weather, rp.state.mood)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" · ")
    }
    val affinityPositiveColor = if (theme.isDark) Color(0xFFFF9EBB) else Color(0xFFDB2777)

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = c.surface,
        border = BorderStroke(theme.borderWidth.coerceAtLeast(0.8.dp), c.border),
        shadowElevation = if (theme.isDark) 10.dp else 6.dp,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 600.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(11.dp),
            ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = formatRpActChapter(rp.state.actNumber, rp.state.chapterTitle, isZh),
                        color = c.ink,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (envSummary.isNotEmpty()) {
                        GuMetaText(
                            text = "📍 $envSummary",
                            color = c.muted,
                        )
                    }
                }
                if (triggeredLoreCount > 0) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = c.successBg,
                    ) {
                        Text(
                            text = "📖 $triggeredLoreCount",
                            color = c.success,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(c.surfaceSoft)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = strings.common.close,
                        tint = c.muted,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }

            // Horizontal Scroll Cast Strip (±5 Affinity + Mood)
            if (castOrdered.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    GuMetaText(
                        text = if (isZh) "在场角色 · 好感速调" else "Cast · Quick Affinity",
                        color = c.muted,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        castOrdered.forEach { npc ->
                            val tier = RpEngine.affinityTier(npc.affinity)
                            val tierLabel = strings.rp.affinityTiers[tier.code]
                                ?: if (isZh) tier.zhLabel else tier.enLabel
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = c.surfaceSoft,
                                border = BorderStroke(theme.borderWidth, c.border.copy(alpha = 0.65f)),
                                modifier = Modifier.widthIn(min = 166.dp, max = 196.dp),
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                                    ) {
                                        RpNpcPortraitAvatar(
                                            character = npc,
                                            fallbackName = npc.name,
                                            size = 28.dp,
                                            borderColor = rpAccent.copy(alpha = 0.6f),
                                        )
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(1.dp),
                                        ) {
                                            Text(
                                                text = npc.name,
                                                color = c.ink,
                                                fontSize = 12.5.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            GuMetaText(
                                                text = listOfNotNull(
                                                    npc.mood.takeIf { it.isNotBlank() },
                                                    tierLabel,
                                                ).joinToString(" · "),
                                                color = c.muted,
                                            )
                                        }
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = "♥ ${npc.affinity}",
                                            color = if (npc.affinity < 0) c.danger else affinityPositiveColor,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            QuickMiniStepChip(
                                                label = "-5",
                                                onClick = { onAdjustAffinity(npc.name, -5) },
                                            )
                                            QuickMiniStepChip(
                                                label = "+5",
                                                accent = rpAccent,
                                                onClick = { onAdjustAffinity(npc.name, 5) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // HP / MP / Gold GuInlineStepper Row
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                GuMetaText(
                    text = if (isZh) "角色状态 · 点击步进跳手账调节" else "Vitals · Tap to adjust in State tab",
                    color = c.muted,
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(c.surfaceSoft)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    QuickVitalStepperRow(
                        label = "HP",
                        valueText = "${rp.state.hp}/${rp.state.maxHp}",
                        accentColor = c.danger,
                        onStep = onJumpToStateTab,
                    )
                    QuickVitalStepperRow(
                        label = "MP",
                        valueText = "${rp.state.mp}/${rp.state.maxMp}",
                        accentColor = c.primary,
                        onStep = onJumpToStateTab,
                    )
                    QuickVitalStepperRow(
                        label = if (isZh) "🪙 金币" else "🪙 Gold",
                        valueText = "${rp.state.gold}",
                        accentColor = rpAccent,
                        onStep = onJumpToStateTab,
                    )
                }
            }

            // Model Switcher Row
            Surface(
                onClick = onOpenModelSheet,
                shape = RoundedCornerShape(13.dp),
                color = c.surfaceSoft,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    GuModelAvatar(modelId = selectedModelId, size = 20.dp)
                    Text(
                        text = selectedModelId ?: strings.chat.selectModel,
                        color = c.ink,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (activeModelFreeQuota) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(c.success),
                        )
                    }
                    GuMetaText(
                        text = if (isZh) "切换模型 ▸" else "Switch ▸",
                        color = c.primary,
                    )
                }
            }

            // Single-line OOC Director Note
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(13.dp))
                    .background(c.surfaceSoft)
                    .padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.EditNote,
                    contentDescription = null,
                    tint = rpAccent,
                    modifier = Modifier.size(16.dp),
                )
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (noteDraft.isEmpty()) {
                        Text(
                            text = if (isZh) "单行 OOC 导演备注（随时微调剧情走向）" else "Single-line OOC director note...",
                            color = c.muted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = noteDraft,
                        onValueChange = { noteDraft = it },
                        singleLine = true,
                        textStyle = TextStyle(
                            color = c.ink,
                            fontSize = 12.5.sp,
                        ),
                        cursorBrush = SolidColor(rpAccent),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (noteDraft != rp.authorNote) {
                    Surface(
                        onClick = { onUpdateAuthorNote(noteDraft.trim()) },
                        shape = RoundedCornerShape(999.dp),
                        color = c.primarySoft,
                    ) {
                        Text(
                            text = strings.common.save,
                            color = c.primarySoftInk,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        )
                    }
                }
            }
            }

            HorizontalDivider(thickness = theme.borderWidth, color = c.border.copy(alpha = 0.72f))

            // Pinned Quick Actions Footer (never clipped on any viewport height)
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                RpHudPill(
                    label = strings.rp.quickSaveBtn,
                    icon = Icons.Default.Save,
                    accent = false,
                    accentColor = rpAccent,
                    onClick = onQuickSave,
                )
                RpHudPill(
                    label = if (isZh) "打开全部工坊 ↗" else "Full Studio ↗",
                    icon = Icons.AutoMirrored.Filled.OpenInNew,
                    accent = true,
                    accentColor = rpAccent,
                    onClick = onOpenFullStudio,
                )
            }
        }
    }
}

@Composable
private fun QuickMiniStepChip(
    label: String,
    accent: Color? = null,
    onClick: () -> Unit,
) {
    val theme = LocalAppTheme.current
    val c = theme.colors
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = if (accent != null) {
            accent.copy(alpha = if (theme.isDark) 0.20f else 0.14f)
        } else {
            c.surface
        },
        border = BorderStroke(
            theme.borderWidth.coerceAtLeast(0.6.dp),
            if (accent != null) accent.copy(alpha = if (theme.isDark) 0.50f else 0.36f) else c.border,
        ),
    ) {
        Text(
            text = label,
            color = if (accent != null && theme.isDark) accent else c.ink,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun QuickVitalStepperRow(
    label: String,
    valueText: String,
    accentColor: Color,
    onStep: () -> Unit,
) {
    val c = LocalAppTheme.current.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(accentColor),
            )
            Text(
                text = label,
                color = c.ink,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        GuInlineStepper(
            valueText = valueText,
            onDecrement = onStep,
            onIncrement = onStep,
        )
    }
}
