package com.gugachat.app.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.EmojiEvents
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.rememberAsyncImagePainter
import com.gugachat.app.core.i18n.AppLanguage
import com.gugachat.app.core.i18n.LocalAppStrings
import com.gugachat.app.core.i18n.fmt
import com.gugachat.app.core.storage.LocalMediaPathResolver
import com.gugachat.app.core.theme.AppColors
import com.gugachat.app.core.theme.GuBadge
import com.gugachat.app.core.theme.GuBadgeVariant
import com.gugachat.app.core.theme.GuModalBottomSheet
import com.gugachat.app.core.theme.GuSheetHeader
import com.gugachat.app.core.theme.LocalAppTheme
import com.gugachat.app.domain.chat.ChatMessage
import com.gugachat.app.domain.chat.RpCharacter
import com.gugachat.app.domain.chat.RpChoice
import com.gugachat.app.domain.chat.RpChoiceEval
import com.gugachat.app.domain.chat.RpConfig
import com.gugachat.app.domain.chat.RpEndingRecord
import com.gugachat.app.domain.chat.RpEngine
import com.gugachat.app.domain.chat.RpTurnDelta
import com.gugachat.app.domain.chat.activeVariant
import kotlin.math.abs

internal val PORTRAIT_GRADIENTS = listOf(
    Color(0xFF8B3A62) to Color(0xFF34162E),
    Color(0xFF3A5BA0) to Color(0xFF1A254B),
    Color(0xFF9C662B) to Color(0xFF3E2610),
    Color(0xFF2E7D6F) to Color(0xFF143530),
    Color(0xFF6B4E9B) to Color(0xFF271B44),
    Color(0xFFA04747) to Color(0xFF3D171E),
)

internal fun resolveRpSpeaker(
    msg: ChatMessage?,
    rp: RpConfig?,
    fallbackTitle: String,
): Pair<String, RpCharacter?> {
    val cast = rp?.cast.orEmpty()
    val explicitSpeaker = msg?.activeVariant()?.rpSpeakerName?.trim()?.takeIf { it.isNotEmpty() }
    val matchedNpc = if (explicitSpeaker != null) {
        cast.firstOrNull { c ->
            c.name.trim().equals(explicitSpeaker, ignoreCase = true) ||
                c.aliases.any { it.trim().equals(explicitSpeaker, ignoreCase = true) }
        } ?: cast.firstOrNull { c ->
            !c.isPlayer && (
                c.name.contains(explicitSpeaker, ignoreCase = true) ||
                    explicitSpeaker.contains(c.name, ignoreCase = true)
                )
        }
    } else {
        cast.firstOrNull { !it.isPlayer && it.inScene }
            ?: cast.firstOrNull { !it.isPlayer }
    }
    val displayName = explicitSpeaker
        ?: matchedNpc?.name?.takeIf { it.isNotBlank() }
        ?: rp?.title?.takeIf { it.isNotBlank() }
        ?: fallbackTitle
    return displayName to matchedNpc
}

@Composable
fun RpNpcPortraitAvatar(
    character: RpCharacter?,
    fallbackName: String,
    size: Dp = 36.dp,
    modifier: Modifier = Modifier,
    cornerRadius: Dp? = null,
    borderColor: Color? = null,
) {
    val c = LocalAppTheme.current.colors
    val ctx = LocalContext.current
    val displayName = character?.name?.takeIf { it.isNotBlank() } ?: fallbackName
    val shape = if (cornerRadius != null) RoundedCornerShape(cornerRadius) else CircleShape
    val effectiveBorder = borderColor ?: c.accent.copy(alpha = 0.45f)
    val resolvedPath = remember(character?.avatarPath) {
        character?.avatarPath?.trim()?.takeIf { it.isNotEmpty() }
    }
    val avatarModel = remember(resolvedPath) {
        LocalMediaPathResolver.resolveImageModel(ctx, resolvedPath)
    }

    if (avatarModel != null) {
        Image(
            painter = rememberAsyncImagePainter(avatarModel),
            contentDescription = displayName,
            contentScale = ContentScale.Crop,
            alignment = Alignment.TopCenter,
            modifier = modifier
                .size(size)
                .clip(shape)
                .border(0.8.dp, effectiveBorder, shape),
        )
    } else {
        val pair = PORTRAIT_GRADIENTS[abs(displayName.hashCode()) % PORTRAIT_GRADIENTS.size]
        val initial = displayName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "✦"
        val fontSize = (size.value * 0.42f).coerceIn(11f, 28f).sp
        Box(
            modifier = modifier
                .size(size)
                .clip(shape)
                .background(Brush.linearGradient(listOf(pair.first, pair.second)))
                .border(0.8.dp, effectiveBorder, shape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = initial,
                color = Color(0xFFFFF5E1),
                fontSize = fontSize,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
internal fun RpHudPill(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    accent: Boolean = false,
    accentColor: Color = LocalAppTheme.current.colors.accent,
) {
    val theme = LocalAppTheme.current
    val c = theme.colors
    val bgColor = when {
        accent -> accentColor.copy(alpha = if (theme.isDark) 0.20f else 0.14f)
        theme.isDark -> c.surfaceSoft
        else -> c.surface
    }
    val borderColor = if (accent) {
        accentColor.copy(alpha = if (theme.isDark) 0.56f else 0.44f)
    } else {
        c.border
    }
    val iconTint = if (accent) accentColor else c.muted
    val textColor = c.ink

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = bgColor,
        border = BorderStroke(theme.borderWidth.coerceAtLeast(0.6.dp), borderColor),
        modifier = Modifier.heightIn(min = 30.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.5.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = label,
                color = textColor,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun RpHudIconPill(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    accent: Boolean = false,
    accentColor: Color = LocalAppTheme.current.colors.accent,
) {
    val theme = LocalAppTheme.current
    val c = theme.colors
    val bgColor = when {
        accent -> accentColor.copy(alpha = if (theme.isDark) 0.20f else 0.14f)
        theme.isDark -> c.surfaceSoft
        else -> c.surface
    }
    val borderColor = if (accent) {
        accentColor.copy(alpha = if (theme.isDark) 0.56f else 0.44f)
    } else {
        c.border
    }
    val iconTint = if (accent) accentColor else c.ink

    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = bgColor,
        border = BorderStroke(theme.borderWidth.coerceAtLeast(0.6.dp), borderColor),
        modifier = Modifier.size(32.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = iconTint,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

private val GREETING_WHITESPACE_RE = Regex("\\s+")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RpGreetingPickerSheet(
    greetings: List<String>,
    activeIndex: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val strings = LocalAppStrings.current
    val theme = LocalAppTheme.current
    val c = theme.colors
    val isZh = strings.language == AppLanguage.ZH
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    GuModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
        ) {
            GuSheetHeader(
                title = if (isZh) "选择开场白" else "Choose Opening Greeting",
                subtitle = if (isZh) "共 ${greetings.size} 个开场分支，发送首条消息前可随时切换" else "${greetings.size} opening greetings available before turn 1",
                onClose = onDismiss,
                closeContentDescription = strings.common.close,
            )
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(greetings.size, key = { it }) { idx ->
                    val raw = greetings[idx]
                    val preview = raw.trim().replace(GREETING_WHITESPACE_RE, " ")
                    val selected = idx == activeIndex
                    Surface(
                        onClick = { onSelect(idx) },
                        shape = RoundedCornerShape(14.dp),
                        color = if (selected) c.primarySoft else c.surface,
                        border = if (selected) {
                            BorderStroke(1.dp, c.primary.copy(alpha = 0.45f))
                        } else if (theme.isDark) {
                            BorderStroke(theme.borderWidth, c.border)
                        } else {
                            null
                        },
                        shadowElevation = if (selected || theme.isDark) 0.dp else 0.8.dp,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = when {
                                        idx == 0 && isZh -> "主开场 #1"
                                        idx == 0 -> "Main Greeting #1"
                                        isZh -> "备用开场 #${idx + 1}"
                                        else -> "Alternate Greeting #${idx + 1}"
                                    },
                                    color = if (selected) c.primarySoftInk else c.ink,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = preview,
                                    color = c.muted,
                                    fontSize = 12.sp,
                                    lineHeight = 17.5.sp,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (selected) {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = null,
                                    tint = c.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RpTurnDeltaStrip(
    deltas: List<RpTurnDelta>,
    modifier: Modifier = Modifier,
    onDarkStage: Boolean = LocalAppTheme.current.isDark,
) {
    if (deltas.isEmpty()) return
    val c = LocalAppTheme.current.colors

    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        deltas.forEach { delta ->
            val (bg, fg, border) = resolveDeltaColors(delta, onDarkStage, c)
            val displayText = formatDeltaLabel(delta)
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = bg,
                border = BorderStroke(0.6.dp, border),
            ) {
                Text(
                    text = displayText,
                    color = fg,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }
    }
}

internal fun formatDeltaLabel(delta: RpTurnDelta): String {
    val raw = delta.label.trim()
    if (raw.isEmpty()) return raw
    return when (delta.kind.lowercase()) {
        "affinity" -> if (raw.contains("♥")) raw else "♥ $raw"
        "gold" -> if (raw.contains("🪙")) raw else "🪙 $raw"
        "ending" -> if (raw.contains("🏆")) raw else "🏆 $raw"
        "chapter" -> if (raw.contains("🎬")) raw else "🎬 $raw"
        "quest" -> if (raw.contains("📜")) raw else "📜 $raw"
        else -> raw
    }
}

internal fun resolveDeltaColors(
    delta: RpTurnDelta,
    onDarkStage: Boolean,
    c: AppColors,
): Triple<Color, Color, Color> {
    if (onDarkStage) {
        val baseBg = c.surfaceSoft
        return when (delta.kind.lowercase()) {
            "affinity" -> if (delta.positive) {
                Triple(Color(0xFF3B1D2C), Color(0xFFFFB4CE), Color(0x70F472B6))
            } else {
                Triple(c.dangerBg, c.danger, c.danger.copy(alpha = 0.45f))
            }
            "hp" -> if (delta.positive) {
                Triple(c.successBg, c.success, c.success.copy(alpha = 0.45f))
            } else {
                Triple(c.dangerBg, c.danger, c.danger.copy(alpha = 0.45f))
            }
            "mp" -> if (delta.positive) {
                Triple(c.primarySoft, c.primarySoftInk, c.primary.copy(alpha = 0.45f))
            } else {
                Triple(c.warningBg, c.warning, c.warning.copy(alpha = 0.45f))
            }
            "gold", "chapter" -> Triple(c.tag, c.tagInk, c.accent.copy(alpha = 0.48f))
            "ending" -> if (delta.positive) {
                Triple(c.tag, c.tagInk, c.accent.copy(alpha = 0.58f))
            } else {
                Triple(c.dangerBg, c.danger, c.danger.copy(alpha = 0.55f))
            }
            "item_add", "quest" -> Triple(c.primarySoft, c.primarySoftInk, c.primary.copy(alpha = 0.42f))
            "item_remove" -> Triple(c.warningBg, c.warning, c.warning.copy(alpha = 0.42f))
            "flag" -> Triple(baseBg, c.muted, c.border)
            else -> if (delta.positive) {
                Triple(c.primarySoft, c.primarySoftInk, c.primary.copy(alpha = 0.42f))
            } else {
                Triple(c.dangerBg, c.danger, c.danger.copy(alpha = 0.45f))
            }
        }
    }
    return when (delta.kind.lowercase()) {
        "affinity" -> if (delta.positive) {
            Triple(Color(0xFFFCE7F3), Color(0xFFBE185D), Color(0x66EC4899))
        } else {
            Triple(c.dangerBg, c.danger, c.danger.copy(alpha = 0.35f))
        }
        "hp" -> if (delta.positive) {
            Triple(c.successBg, c.success, c.success.copy(alpha = 0.35f))
        } else {
            Triple(c.dangerBg, c.danger, c.danger.copy(alpha = 0.35f))
        }
        "mp" -> if (delta.positive) {
            Triple(c.primarySoft, c.primarySoftInk, c.primary.copy(alpha = 0.35f))
        } else {
            Triple(c.warningBg, c.warning, c.warning.copy(alpha = 0.35f))
        }
        "gold", "chapter" -> Triple(c.tag, c.tagInk, c.accent.copy(alpha = 0.4f))
        "ending" -> if (delta.positive) {
            Triple(c.tag, c.tagInk, c.accent.copy(alpha = 0.5f))
        } else {
            Triple(c.dangerBg, c.danger, c.danger.copy(alpha = 0.45f))
        }
        "item_add" -> Triple(c.successBg, c.success, c.success.copy(alpha = 0.35f))
        "item_remove" -> Triple(c.warningBg, c.warning, c.warning.copy(alpha = 0.35f))
        "quest" -> Triple(c.primarySoft, c.primarySoftInk, c.primary.copy(alpha = 0.32f))
        "flag" -> Triple(c.surfaceSoft, c.muted, c.border)
        else -> if (delta.positive) {
            Triple(c.primarySoft, c.primarySoftInk, c.primary.copy(alpha = 0.35f))
        } else {
            Triple(c.dangerBg, c.danger, c.danger.copy(alpha = 0.35f))
        }
    }
}

@Composable
fun RpEndingCard(
    ending: RpEndingRecord,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val theme = LocalAppTheme.current
    val c = theme.colors
    val isDark = theme.isDark
    val code = ending.code.trim().uppercase().ifBlank { "NE" }

    val (gradientColors, accentColor, badgeVariant) = if (isDark) {
        when (code) {
            "HE" -> Triple(
                listOf(Color(0xFF2B2212), Color(0xFF1A2A20)),
                Color(0xFFF5B73B),
                GuBadgeVariant.HONEY,
            )
            "TE" -> Triple(
                listOf(Color(0xFF1A2246), Color(0xFF2A1C46)),
                Color(0xFF819BFF),
                GuBadgeVariant.BLUE,
            )
            "BE" -> Triple(
                listOf(Color(0xFF34131B), Color(0xFF1C1018)),
                Color(0xFFF87171),
                GuBadgeVariant.DANGER,
            )
            else -> Triple(
                listOf(c.surfaceElevated, c.surfaceSoft),
                c.accent,
                GuBadgeVariant.AMBER,
            )
        }
    } else {
        when (code) {
            "HE" -> Triple(
                listOf(Color(0xFFFFF8E6), Color(0xFFECFDF3)),
                Color(0xFFB45309),
                GuBadgeVariant.HONEY,
            )
            "TE" -> Triple(
                listOf(Color(0xFFEEF2FF), Color(0xFFF5F0FF)),
                Color(0xFF344ED6),
                GuBadgeVariant.BLUE,
            )
            "BE" -> Triple(
                listOf(Color(0xFFFEF2F2), Color(0xFFFFF1F2)),
                Color(0xFFDC2626),
                GuBadgeVariant.DANGER,
            )
            else -> Triple(
                listOf(c.surface, c.surfaceSoft),
                c.accent,
                GuBadgeVariant.AMBER,
            )
        }
    }

    val titleColor = if (isDark) Color(0xFFFDF8EE) else c.ink
    val summaryColor = if (isDark) Color(0xFFD6DCEB) else c.muted

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = Color.Transparent,
        border = BorderStroke(0.8.dp, accentColor.copy(alpha = if (isDark) 0.58f else 0.36f)),
        shadowElevation = if (isDark) 3.dp else 1.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Brush.horizontalGradient(gradientColors))
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(accentColor.copy(alpha = if (isDark) 0.18f else 0.13f))
                    .border(0.8.dp, accentColor.copy(alpha = if (isDark) 0.55f else 0.36f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Default.EmojiEvents,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(22.dp),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    GuBadge(code, variant = badgeVariant)
                    Text(
                        text = strings.rp.endingUnlockedBanner,
                        color = accentColor,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text(
                    text = ending.title,
                    color = titleColor,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (ending.summary.isNotBlank()) {
                    Text(
                        text = ending.summary,
                        color = summaryColor,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RpChoiceDeck(
    choices: List<RpChoice>,
    rp: RpConfig?,
    isRefreshing: Boolean,
    onSelectChoice: (RpChoice, bypassLock: Boolean) -> Unit,
    onRefreshChoices: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    accentColor: Color? = null,
) {
    val strings = LocalAppStrings.current
    val theme = LocalAppTheme.current
    val c = theme.colors
    val isDark = theme.isDark
    val isZh = strings.language == AppLanguage.ZH
    val rpHighlight = accentColor ?: c.accent
    var forceConfirmTarget by remember { mutableStateOf<Pair<RpChoice, String>?>(null) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Inline non-modal lock bypass confirm bar (no AlertDialog)
        forceConfirmTarget?.let { (choice, reason) ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = c.dangerBg,
                border = BorderStroke(0.8.dp, c.danger.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = strings.rp.choiceForceConfirmMsg.fmt("reason" to reason),
                        color = if (isDark) Color(0xFFFECACA) else c.danger,
                        fontSize = 11.5.sp,
                        lineHeight = 15.5.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = { forceConfirmTarget = null },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = strings.common.cancel,
                            color = c.muted,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    Surface(
                        onClick = {
                            forceConfirmTarget = null
                            onSelectChoice(choice, true)
                        },
                        shape = RoundedCornerShape(999.dp),
                        color = c.danger,
                    ) {
                        Text(
                            text = strings.rp.choiceForceProceed,
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }

        choices.forEachIndexed { idx, choice ->
            val eval = remember(choice, rp) {
                if (rp != null) RpEngine.evaluateChoiceCondition(choice, rp) else RpChoiceEval(unlocked = true)
            }
            val reasonText = (if (isZh) eval.reasonZh else eval.reasonEn)
                ?.takeIf { it.isNotBlank() }
                ?: choice.conditionText?.takeIf { it.isNotBlank() }
                ?: strings.rp.choiceLockedLabel
            val hasExplicitCondition = !choice.conditionText.isNullOrBlank() ||
                !choice.requiresStat.isNullOrBlank() ||
                !choice.requiresAffinityNpc.isNullOrBlank() ||
                !choice.requiresItem.isNullOrBlank() ||
                !choice.requiresFlag.isNullOrBlank()

            val toneAccent = resolveChoiceToneAccent(
                tone = choice.tone,
                unlocked = eval.unlocked,
                onDarkStage = isDark,
                fallback = rpHighlight,
            )
            val cardBg = when {
                !eval.unlocked -> c.surfaceSoft.copy(alpha = if (isDark) 0.72f else 0.86f)
                isDark -> c.surfaceElevated
                else -> c.surfaceSoft.copy(alpha = 0.62f)
            }
            val cardBorderColor = if (!eval.unlocked) {
                c.border
            } else {
                toneAccent.copy(alpha = if (isDark) 0.42f else 0.36f)
            }
            val titleColor = if (!eval.unlocked) c.muted else c.ink
            val subtitleColor = c.muted
            val badgeOnAccentInk = if (toneAccent.luminance() > 0.65f) Color(0xFF141821) else Color.White

            Surface(
                onClick = {
                    if (!enabled) return@Surface
                    if (eval.unlocked) {
                        onSelectChoice(choice, false)
                    } else {
                        forceConfirmTarget = choice to reasonText
                    }
                },
                enabled = enabled,
                shape = RoundedCornerShape(12.dp),
                color = cardBg,
                border = BorderStroke(
                    width = theme.borderWidth.coerceAtLeast(0.7.dp),
                    color = cardBorderColor,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(if (eval.unlocked) 1f else 0.84f),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .drawBehind {
                            val stripW = 3.dp.toPx()
                            drawRect(
                                color = toneAccent.copy(alpha = if (eval.unlocked) 0.92f else 0.48f),
                                topLeft = Offset.Zero,
                                size = Size(stripW, size.height),
                            )
                        }
                        .padding(start = 12.dp, end = 10.dp, top = 7.dp, bottom = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(20.dp)
                            .clip(CircleShape)
                            .background(if (!eval.unlocked) c.muted.copy(alpha = 0.45f) else toneAccent),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (!eval.unlocked) {
                            Icon(
                                imageVector = Icons.Default.Lock,
                                contentDescription = strings.rp.choiceLockedLabel,
                                tint = Color.White,
                                modifier = Modifier.size(11.dp),
                            )
                        } else {
                            Text(
                                text = "${idx + 1}",
                                color = badgeOnAccentInk,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }

                    val toneMeta = resolveChoiceTone(choice.tone, isZh)
                    val hasSkill = !choice.skillCheck.isNullOrBlank()
                    val hasCost = (choice.costGold ?: 0) > 0
                    val showConditionPill = !eval.unlocked || hasExplicitCondition

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = choice.label,
                                color = titleColor,
                                fontSize = 13.sp,
                                lineHeight = 17.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (hasSkill) {
                                val dcSuffix = choice.difficulty?.let { " DC$it" }.orEmpty()
                                ChoiceMetaChip(
                                    text = "🎲${choice.skillCheck}$dcSuffix",
                                    variant = GuBadgeVariant.HONEY,
                                    onDarkStage = isDark,
                                )
                            } else if (toneMeta != null) {
                                ChoiceMetaChip(
                                    text = toneMeta.first,
                                    variant = toneMeta.second,
                                    onDarkStage = isDark,
                                )
                            }
                        }

                        if (!choice.consequenceHint.isNullOrBlank() || hasCost || showConditionPill || (hasSkill && toneMeta != null)) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                if (!choice.consequenceHint.isNullOrBlank()) {
                                    Text(
                                        text = choice.consequenceHint,
                                        color = subtitleColor,
                                        fontSize = 11.sp,
                                        lineHeight = 14.sp,
                                        fontStyle = FontStyle.Italic,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (hasSkill && toneMeta != null) {
                                    ChoiceMetaChip(
                                        text = toneMeta.first,
                                        variant = toneMeta.second,
                                        onDarkStage = isDark,
                                    )
                                }
                                if (hasCost) {
                                    ChoiceMetaChip(
                                        text = "🪙 ${choice.costGold}",
                                        variant = GuBadgeVariant.AMBER,
                                        onDarkStage = isDark,
                                    )
                                }
                                if (!eval.unlocked) {
                                    ChoiceMetaChip(
                                        text = "🔒 $reasonText",
                                        variant = GuBadgeVariant.DANGER,
                                        onDarkStage = isDark,
                                    )
                                } else if (hasExplicitCondition) {
                                    val metLabel = choice.conditionText?.takeIf { it.isNotBlank() }
                                        ?: if (isZh) "条件满足" else "Unlocked"
                                    ChoiceMetaChip(
                                        text = "✓ $metLabel",
                                        variant = GuBadgeVariant.EMERALD,
                                        onDarkStage = isDark,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                onClick = onRefreshChoices,
                enabled = enabled && !isRefreshing,
                shape = RoundedCornerShape(999.dp),
                color = c.surfaceSoft,
                border = BorderStroke(theme.borderWidth.coerceAtLeast(0.6.dp), c.border),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (isRefreshing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            strokeWidth = 1.8.dp,
                            color = rpHighlight,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = null,
                            tint = c.muted,
                            modifier = Modifier.size(13.dp),
                        )
                    }
                    Text(
                        text = if (isRefreshing) strings.rp.refreshingChoices else strings.rp.refreshChoicesBtn,
                        color = c.muted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}

internal fun resolveChoiceToneAccent(
    tone: String?,
    unlocked: Boolean,
    onDarkStage: Boolean,
    fallback: Color,
): Color {
    if (!unlocked) return Color(0xFF64748B)
    return when (tone?.trim()?.lowercase().orEmpty()) {
        "romantic", "flirt", "love", "心动", "暧昧", "情愫" ->
            if (onDarkStage) Color(0xFFF43F7A) else Color(0xFFE11D48)
        "cunning", "scheme", "intrigue", "权谋", "心机", "calm", "rational", "冷静", "理性" ->
            if (onDarkStage) Color(0xFFD98B1C) else Color(0xFFC96F0A)
        "bold", "brave", "adventure", "冒险", "果断", "mystery", "probe", "test", "试探", "悬疑", "探查" ->
            if (onDarkStage) Color(0xFF4968F2) else Color(0xFF4361EE)
        "gentle", "kind", "温柔", "安抚" ->
            if (onDarkStage) Color(0xFF22B573) else Color(0xFF15803D)
        "be", "danger", "risk", "be预警", "高危", "危险" ->
            if (onDarkStage) Color(0xFFEF4444) else Color(0xFFDC2626)
        else -> fallback
    }
}

internal fun resolveChoiceTone(tone: String?, isZh: Boolean): Pair<String, GuBadgeVariant>? {
    val raw = tone?.trim().orEmpty()
    if (raw.isEmpty()) return null
    return when (raw.lowercase()) {
        "romantic", "flirt", "love", "心动", "暧昧", "情愫" ->
            (if (isZh) "心动" else "Romantic") to GuBadgeVariant.HONEY
        "cunning", "scheme", "intrigue", "权谋", "心机" ->
            (if (isZh) "权谋" else "Cunning") to GuBadgeVariant.AMBER
        "bold", "brave", "adventure", "冒险", "果断" ->
            (if (isZh) "冒险" else "Bold") to GuBadgeVariant.BLUE
        "mystery", "probe", "test", "试探", "悬疑", "探查" ->
            (if (isZh) "试探" else "Probe") to GuBadgeVariant.BLUE
        "gentle", "kind", "温柔", "安抚" ->
            (if (isZh) "温柔" else "Gentle") to GuBadgeVariant.EMERALD
        "calm", "rational", "冷静", "理性" ->
            (if (isZh) "冷静" else "Calm") to GuBadgeVariant.NEUTRAL
        "be", "danger", "risk", "be预警", "高危", "危险" ->
            (if (isZh) "BE预警" else "BE Risk") to GuBadgeVariant.DANGER
        else -> raw to GuBadgeVariant.NEUTRAL
    }
}

@Composable
internal fun ChoiceMetaChip(
    text: String,
    variant: GuBadgeVariant,
    onDarkStage: Boolean,
) {
    if (!onDarkStage) {
        GuBadge(text = text, variant = variant)
        return
    }
    val (bg, fg, border) = when (variant) {
        GuBadgeVariant.HONEY -> Triple(Color(0xCC3B2613), Color(0xFFFDE68A), Color(0x66F59E0B))
        GuBadgeVariant.AMBER -> Triple(Color(0xCC3A2711), Color(0xFFFCD34D), Color(0x66F59E0B))
        GuBadgeVariant.BLUE -> Triple(Color(0xCC18264A), Color(0xFF93C5FD), Color(0x6660A5FA))
        GuBadgeVariant.EMERALD -> Triple(Color(0xCC123023), Color(0xFF86EFAC), Color(0x664ADE80))
        GuBadgeVariant.DANGER -> Triple(Color(0xCC3C161D), Color(0xFFFCA5A5), Color(0x66F87171))
        GuBadgeVariant.NEUTRAL -> Triple(Color(0xAA1F273B), Color(0xFFCBD5E1), Color(0x4494A3B8))
    }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = bg,
        border = BorderStroke(0.5.dp, border),
    ) {
        Text(
            text = text,
            color = fg,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}
