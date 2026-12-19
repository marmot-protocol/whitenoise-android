package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import dev.ipf.whitenoise.android.state.OutgoingMessageIndicator
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.AccountActionColors
import dev.ipf.whitenoise.android.ui.common.FailedDeliveryBadge
import dev.ipf.whitenoise.android.ui.common.InvitationBadge
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseListItemDefaults
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSelectionCheckbox
import dev.ipf.whitenoise.android.ui.common.chatRowBadgeDiameter
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.rememberedRelativeTime
import dev.ipf.whitenoise.android.ui.conversation.messages.OutgoingIndicatorIcon
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme
import kotlin.math.roundToInt

internal const val CHAT_ROW_SELECTION_INDICATOR_TAG = "chat-row-selection-indicator"

private val ChatRowContentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)

/**
 * The text column's floor. The row's own height comes from its [ListItem], whose minimum is larger than
 * this; the prototype's 68-72 dp row would mean taking the row off ListItem, as the pre-port list did
 * with a plain Row and `heightIn(min = 72.dp)`.
 */
private val ChatRowMinimumHeight = 72.dp

/** Native prototype list item with the production selection and metadata visibility contract. */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("FunctionNaming", "LongMethod", "LongParameterList")
@Composable
internal fun ChatRowLayout(
    title: String,
    timestampAt: ULong,
    // Retained for existing row-layout callers; the prototype timestamp uses a uniform color.
    @Suppress("UnusedParameter", "UNUSED_PARAMETER") rowHasUnread: Boolean,
    selectionMode: Boolean,
    selected: Boolean,
    leadingContent: @Composable () -> Unit,
    supportingContent: @Composable () -> Unit,
    supportingMetadata: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
    titleMetadata: @Composable () -> Unit = {},
    onClick: () -> Unit = {},
    interactionsEnabled: Boolean = true,
    consumeSelectionLongPress: Boolean = selectionMode,
    menuHighlighted: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val selectedColor = if (isAmoledSurfaceTheme()) Color.White.copy(alpha = 0.16f) else scheme.surfaceContainerHigh
    ListItem(
        // Stay visually enabled across list motion: a disabled ListItem paints the title in the disabled
        // colour for a frame, which read as a grey flash when switching folders. Pointer gating lives on the
        // list container.
        onClick = { if (interactionsEnabled) onClick() },
        enabled = true,
        // A selection-mode hold must not turn into a tap on release. The range gesture, when active,
        // is owned by AnchoredDragSelection on the modifier and must remain the sole long-press owner.
        onLongClick = if (consumeSelectionLongPress) ({}) else null,
        modifier =
            modifier.semantics {
                this.selected = selected
                if (selectionMode) {
                    role = Role.Checkbox
                    toggleableState = if (selected) ToggleableState.On else ToggleableState.Off
                }
            },
        shapes = WhiteNoiseListItemDefaults.shapes(),
        colors =
            ListItemDefaults.colors(
                containerColor = if (selected || menuHighlighted) selectedColor else scheme.surface,
            ),
        contentPadding = ChatRowContentPadding,
        leadingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ChatRowSelectionStrip(selectionMode, selected)
                leadingContent()
            }
        },
        content = {
            ChatRowTextLayout(
                title = {
                    EmojiLabel(title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                metadata = titleMetadata,
                timestamp = {
                    Text(
                        rememberedRelativeTime(timestampAt),
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                },
                preview = {
                    CompositionLocalProvider(LocalContentColor provides scheme.onSurfaceVariant) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium) { supportingContent() }
                    }
                },
                status = { supportingMetadata?.invoke() },
            )
        },
    )
}

/**
 * Adapted from pinned prototype ChatListRow.kt. One content slot avoids Material's inherited supporting
 * baseline query during lazy reuse. Only the direct title/time Text baselines are read. Production's
 * preview can include a delivery Row; the row keeps one minimum height and lets a large font or a
 * two-line search snippet grow past it on its measured height rather than an inherited baseline.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("FunctionNaming", "LongMethod")
@Composable
private fun ChatRowTextLayout(
    title: @Composable () -> Unit,
    metadata: @Composable () -> Unit,
    timestamp: @Composable () -> Unit,
    preview: @Composable () -> Unit,
    status: @Composable () -> Unit,
) {
    val verticalAlignment = ListItemDefaults.verticalAlignment()
    // Material's own list spacing, not this row's outer inset, sets the inner text minimum,
    // exactly as the prototype does. Subtracting the tighter outer inset instead made every
    // row 4 dp taller and cost the list the partly-visible row at the fold.
    val padding = ListItemDefaults.ContentPadding
    Layout(
        contents =
            listOf(
                title,
                {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        metadata()
                    }
                },
                timestamp,
                preview,
                status,
            ),
    ) { slots, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val trailingGap = 8.dp.roundToPx()
        val time = slots[2].firstOrNull()?.measure(loose)
        val timeSpace = if (time == null) 0 else time.width + trailingGap
        val icons = slots[1].single().measure(loose.offset(horizontal = -timeSpace))
        val iconGap = if (icons.width > 0) 4.dp.roundToPx() else 0
        val name = slots[0].single().measure(loose.offset(horizontal = -timeSpace - icons.width - iconGap))
        val nameGroupHeight = maxOf(name.height, icons.height)
        val nameInset = (nameGroupHeight - name.height) / 2
        val baseline = maxOf(nameInset + name[FirstBaseline], time?.get(FirstBaseline) ?: 0)
        val groupY = baseline - nameInset - name[FirstBaseline]
        val timeY = time?.let { baseline - it[FirstBaseline] } ?: 0
        val headlineHeight = maxOf(groupY + nameGroupHeight, timeY + (time?.height ?: 0))
        val badge = slots[4].firstOrNull()?.measure(loose.offset(vertical = -headlineHeight))
        val badgeSpace = if (badge == null || badge.width == 0) 0 else badge.width + trailingGap
        val message = slots[3].single().measure(loose.offset(horizontal = -badgeSpace, vertical = -headlineHeight))
        val textHeight = headlineHeight + maxOf(message.height, badge?.height ?: 0)
        val width =
            if (constraints.hasBoundedWidth) {
                constraints.maxWidth
            } else {
                constraints.constrainWidth(
                    maxOf(name.width + iconGap + icons.width + timeSpace, message.width + badgeSpace),
                )
            }
        val minimumHeight = ChatRowMinimumHeight
        val contentMinimum =
            (minimumHeight - padding.calculateTopPadding() - padding.calculateBottomPadding()).roundToPx()
        val height = constraints.constrainHeight(maxOf(textHeight, contentMinimum))
        val contentY = verticalAlignment.align(textHeight, height)
        layout(width, height) {
            name.placeRelative(0, contentY + groupY + nameInset)
            icons.placeRelative(name.width + iconGap, contentY + groupY + (nameGroupHeight - icons.height) / 2)
            time?.placeRelative(width - time.width, contentY + timeY)
            message.placeRelative(0, contentY + headlineHeight)
            badge?.placeRelative(width - badge.width, contentY + headlineHeight)
        }
    }
}

/** Trailing metadata of a row: time, unread or marked-unread badge, invitation or failed-delivery badge. */
@Suppress("FunctionNaming")
@Composable
internal fun ChatRowSupportingMetadata(
    pendingConfirmation: Boolean,
    rowHasUnread: Boolean,
    rowUnreadCount: ULong,
    unreadMention: Boolean,
    actionColors: AccountActionColors?,
    pinned: Boolean,
    evicted: Boolean = false,
    deliveryIndicator: OutgoingMessageIndicator? = null,
) {
    if (pendingConfirmation) {
        InvitationBadge(actionColors = actionColors)
    } else {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (pinned) PinnedBadge()
            if (evicted) EvictedLabel()
            when (deliveryIndicator) {
                null -> Unit
                OutgoingMessageIndicator.Failed -> FailedDeliveryBadge()
                else -> ChatRowDeliveryGlyph(deliveryIndicator)
            }
            if (rowHasUnread && unreadMention) MentionBadge()
            ChatUnreadBadgeMotion(rowHasUnread, rowUnreadCount, actionColors)
        }
    }
}

/**
 * The bubble's own delivery glyph at row-metadata weight: the pending clock while sending, the filled
 * check disc once sent. Reused rather than redrawn so a row and its conversation never disagree about
 * what a message's state looks like.
 */
@Suppress("FunctionNaming")
@Composable
private fun ChatRowDeliveryGlyph(indicator: OutgoingMessageIndicator) {
    Box(Modifier.size(chatRowBadgeDiameter()), contentAlignment = Alignment.Center) {
        OutgoingIndicatorIcon(indicator, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** The row owns toggle semantics; its leading circular mark is decorative and never a second target. */
@Suppress("FunctionNaming")
@Composable
internal fun ChatRowSelectionIndicator(selected: Boolean) {
    WhiteNoiseSelectionCheckbox(checked = selected, tag = CHAT_ROW_SELECTION_INDICATOR_TAG)
}

/** Only the measured leading strip moves; the real row owns selection semantics from the first frame. */
@Composable
@Suppress("FunctionNaming")
internal fun ChatRowSelectionStrip(
    selectionMode: Boolean,
    selected: Boolean,
) {
    val initiallySelected = remember { selectionMode }
    val everEnteredSelection = remember { booleanArrayOf(selectionMode) }
    if (selectionMode) everEnteredSelection[0] = true
    if (!everEnteredSelection[0]) return
    val animationsEnabled = rememberSystemAnimationsEnabled()
    val target = if (selectionMode) 1f else 0f
    val progress = remember { Animatable(if (initiallySelected) 1f else 0f) }
    LaunchedEffect(selectionMode, animationsEnabled) {
        if (animationsEnabled) {
            progress.animateTo(target, tween(SELECTION_STRIP_ANIMATION_MILLIS))
        } else {
            progress.snapTo(target)
        }
    }
    // Ordinary rows compose no checkbox; an exiting strip stays until its width reaches zero.
    val exiting by remember(progress) { derivedStateOf { progress.value > 0f } }
    if (!selectionMode && !exiting) return
    Layout(
        content = { ChatRowSelectionIndicator(selected) },
        modifier = Modifier.clipToBounds(),
    ) { measurables, constraints ->
        val indicatorSize = 24.dp.roundToPx()
        val fullWidth = indicatorSize + 8.dp.roundToPx()
        val indicator = measurables.single().measure(Constraints.fixed(indicatorSize, indicatorSize))
        val fraction = if (animationsEnabled) progress.value else target
        val width = (fullWidth * fraction).roundToInt().coerceIn(0, constraints.maxWidth)
        layout(width, indicator.height) {
            indicator.placeRelative(width - fullWidth, 0)
        }
    }
}

private const val SELECTION_STRIP_ANIMATION_MILLIS = 160
