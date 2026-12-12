@file:OptIn(ExperimentalMaterial3Api::class)

package dev.ipf.whitenoise.android.ui.conversation.reactions

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.ReactionParticipant
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.PersonAvatar
import dev.ipf.whitenoise.android.ui.common.PublicKeyCopyText
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseFilterChip
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseListItemDefaults
import dev.ipf.whitenoise.android.ui.common.abbreviatesPublicKey
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.design.KeyboardSafePopup
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

/** Keeps a reactor-sheet filter while its emoji remains present in the live participant list. */
internal fun retainedReactionFilter(
    selectedEmoji: String?,
    participants: List<ReactionParticipant>,
): String? = selectedEmoji?.takeIf { emoji -> participants.any { it.emoji == emoji } }

/** Returns every reactor or only those matching the selected emoji. */
internal fun filteredReactionParticipants(
    participants: List<ReactionParticipant>,
    selectedEmoji: String?,
): List<ReactionParticipant> = selectedEmoji?.let { emoji -> participants.filter { it.emoji == emoji } } ?: participants

/** Counts reactors per emoji and orders the filters by popularity, then emoji. */
internal fun reactionEmojiCounts(participants: List<ReactionParticipant>): List<Pair<String, Int>> =
    participants
        .groupingBy { it.emoji }
        .eachCount()
        .toList()
        .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })

/** Attaches the reaction summary to the bubble's outer edge. */
internal fun Modifier.reactionSummaryAttachment(outgoing: Boolean): Modifier =
    padding(
        if (outgoing) {
            PaddingValues(end = REACTION_BUBBLE_EDGE_INSET)
        } else {
            PaddingValues(start = REACTION_BUBBLE_EDGE_INSET)
        },
    ).layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        val overlap = REACTION_BUBBLE_OVERLAP.roundToPx()
        val height = (placeable.height - overlap).coerceAtLeast(0)
        layout(placeable.width, height) {
            placeable.place(0, -overlap)
        }
    }

/** Transient read status and retry action for an already scoped complete-reaction sheet. */
internal data class ReactionDetailsReadState(
    val loading: Boolean = false,
    val failed: Boolean = false,
    val hasSnapshot: Boolean = true,
    val viewerAccountId: String? = null,
    val onRetry: () -> Unit = {},
    val tallyArtworkIds: Map<String, String?> = emptyMap(),
)

/**
 * Shows every reactor in a compact card beside the tapped reactions, starting on [initialEmoji]'s filter when given
 * and on All otherwise. Like the long-press menu it floats over a dimmed chat instead of covering the composer.
 * Opening upward, it clears [summaryClearance], the height of the reactions just above its host.
 */
@Composable
@Suppress("LongParameterList")
internal fun ReactionDetailsSheet(
    participants: List<ReactionParticipant>,
    appState: WhiteNoiseAppState,
    onRemoveOwnReaction: ((String) -> Unit)?,
    onDismissRequest: () -> Unit,
    readState: ReactionDetailsReadState =
        ReactionDetailsReadState(viewerAccountId = appState.activeAccount?.accountIdHex),
    initialEmoji: String? = null,
    summaryClearance: Dp = ReactionDetailsSummaryClearance,
    allowRemoteAvatarFetch: (String) -> Boolean = { sender ->
        !appState.runtimeMirrors.blocks.isBlockedOrUnresolved(appState.activeAccountRef, sender)
    },
) {
    val placement = rememberReactionDetailsPlacement(ReactionDetailsWindowMargin, summaryClearance)
    val dismissLabel = stringResource(R.string.dismiss)
    val title = stringResource(R.string.reactions)
    KeyboardSafePopup(
        expanded = true,
        onDismissRequest = onDismissRequest,
        popupPositionProvider = placement.provider,
        scrimModifier =
            Modifier
                .background(BottomSheetDefaults.ScrimColor)
                .semantics {
                    contentDescription = dismissLabel
                    role = Role.Button
                },
    ) {
        Box(
            Modifier
                .padding(horizontal = ReactionDetailsWindowMargin)
                .widthIn(max = ReactionDetailsMaxWidth)
                .heightIn(max = placement.maxHeight)
                .semantics {
                    isTraversalGroup = true
                    paneTitle = title
                },
        ) {
            ReactionDetailsContent(
                participants = participants,
                appState = appState,
                onRemoveOwnReaction = onRemoveOwnReaction,
                readState = readState,
                initialEmoji = initialEmoji,
                allowRemoteAvatarFetch = allowRemoteAvatarFetch,
            )
        }
    }
}

/** Renders complete reactor snapshots, preserving filters during refresh and offering Retry after failed reads. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun ReactionDetailsContent(
    participants: List<ReactionParticipant>,
    appState: WhiteNoiseAppState,
    onRemoveOwnReaction: ((String) -> Unit)?,
    readState: ReactionDetailsReadState =
        ReactionDetailsReadState(viewerAccountId = appState.activeAccount?.accountIdHex),
    initialEmoji: String? = null,
    allowRemoteAvatarFetch: (String) -> Boolean = { sender ->
        !appState.runtimeMirrors.blocks.isBlockedOrUnresolved(appState.activeAccountRef, sender)
    },
) {
    var selectedEmoji by remember { mutableStateOf(initialEmoji) }
    LaunchedEffect(participants, selectedEmoji) {
        // A still-loading sheet has no participants yet; keep the requested filter until they arrive.
        if (participants.isEmpty()) return@LaunchedEffect
        val retainedFilter = retainedReactionFilter(selectedEmoji, participants)
        if (retainedFilter != selectedEmoji) selectedEmoji = retainedFilter
    }
    val emojiCounts = remember(participants) { reactionEmojiCounts(participants) }
    val visibleParticipants =
        remember(participants, selectedEmoji) { filteredReactionParticipants(participants, selectedEmoji) }

    // The long-press menu's container: rounded on every side, outlined on AMOLED, raised over the dimmed chat.
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MenuDefaults.groupStandardContainerColor,
        shape = MaterialTheme.shapes.extraLarge,
        border = amoledOutlineBorder(),
        tonalElevation = MenuDefaults.TonalElevation,
        shadowElevation = MenuDefaults.ShadowElevation,
    ) {
        // In a band too short for the filters and the list, the whole card scrolls so both stay reachable.
        Column(
            Modifier
                .fillMaxWidth()
                .fadingVerticalScroll()
                .padding(ReactionDetailsCardPadding),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ReactionDetailsReadStatus(readState.loading, readState.failed, readState.hasSnapshot, readState.onRetry)
            if (readState.hasSnapshot) {
                ReactionFilterChips(
                    selectedEmoji = selectedEmoji,
                    emojiCounts = emojiCounts,
                    participantCount = participants.size,
                    tallyArtworkIds = readState.tallyArtworkIds,
                    onSelectedEmoji = { selectedEmoji = it },
                )
            }
            ReactionParticipantList(
                visibleParticipants,
                appState,
                readState.viewerAccountId,
                onRemoveOwnReaction,
                allowRemoteAvatarFetch,
            )
        }
    }
}

/** Keeps stable user/emoji row identities across complete-snapshot refreshes. */
@Composable
@Suppress("FunctionNaming")
private fun ReactionParticipantList(
    participants: List<ReactionParticipant>,
    appState: WhiteNoiseAppState,
    viewerAccountId: String?,
    onRemoveOwnReaction: ((String) -> Unit)?,
    allowRemoteAvatarFetch: (String) -> Boolean,
) {
    WhiteNoiseLazyColumn(
        modifier = Modifier.fillMaxWidth().heightIn(max = ReactionDetailsListMaxHeight),
    ) {
        items(
            participants,
            key = { participant -> "${participant.sender.lowercase()}:${participant.emoji}" },
        ) { participant ->
            val isMine = viewerAccountId?.equals(participant.sender, ignoreCase = true) == true
            ReactionParticipantRow(
                participant = participant,
                appState = appState,
                mine = isMine,
                allowRemoteAvatarFetch = allowRemoteAvatarFetch(participant.sender),
                onRemove =
                    if (isMine && onRemoveOwnReaction != null) {
                        { onRemoveOwnReaction(participant.emoji) }
                    } else {
                        null
                    },
            )
        }
    }
}

/** Distinguishes an unfinished or failed local read from a successfully empty participant list. */
@Composable
@Suppress("FunctionNaming")
private fun ReactionDetailsReadStatus(
    loading: Boolean,
    failed: Boolean,
    hasSnapshot: Boolean,
    onRetry: () -> Unit,
) {
    if (loading) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        if (!hasSnapshot) Text(stringResource(R.string.reaction_details_loading))
    }
    if (failed) {
        Text(stringResource(R.string.reaction_details_load_failed))
        TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
    }
}

/** Renders the All and per-emoji filters while reporting the user's current selection. */
@Composable
@Suppress("FunctionNaming")
private fun ReactionFilterChips(
    selectedEmoji: String?,
    emojiCounts: List<Pair<String, Int>>,
    participantCount: Int,
    tallyArtworkIds: Map<String, String?>,
    onSelectedEmoji: (String?) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        WhiteNoiseFilterChip(
            selected = selectedEmoji == null,
            onClick = { onSelectedEmoji(null) },
            label = { Text("${stringResource(R.string.reaction_filter_all)} · $participantCount") },
        )
        emojiCounts.forEach { (emoji, count) ->
            WhiteNoiseFilterChip(
                selected = selectedEmoji == emoji,
                onClick = { onSelectedEmoji(emoji) },
                label = {
                    ReactionDetailsEmoji(emoji, tallyArtworkIds[emoji], suffix = " $count")
                },
            )
        }
    }
}

/** Native Android reactor row with the original own-reaction removal and profile actions. */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("FunctionNaming", "LongMethod")
// Keep the identity row and its own-reaction actions together as one Compose item.
private fun ReactionParticipantRow(
    participant: ReactionParticipant,
    appState: WhiteNoiseAppState,
    mine: Boolean,
    allowRemoteAvatarFetch: Boolean,
    onRemove: (() -> Unit)?,
) {
    val shortIdentity = reactionParticipantShortIdentity(appState, participant.sender)
    val npub = appState.npubForDisplay(participant.sender)
    val displayName = appState.displayName(participant.sender).ifBlank { shortIdentity }
    val headline: @Composable () -> Unit = {
        if (!mine && abbreviatesPublicKey(displayName, npub)) {
            PublicKeyCopyText(displayName, npub, style = MaterialTheme.typography.bodyLarge, keyboardFocusable = true)
        } else {
            EmojiLabel(
                text = if (mine) stringResource(R.string.you) else displayName,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    val removeHint = stringResource(R.string.reaction_tap_to_remove)
    val subtitle = if (mine) removeHint.takeIf { onRemove != null } else shortIdentity.takeUnless { it == displayName }
    val supporting = reactionParticipantSupporting(mine, subtitle, npub)
    val leading: @Composable () -> Unit = {
        PersonAvatar(
            title = displayName,
            seed = participant.sender,
            size = 40.dp,
            pictureUrl = appState.contactAvatarSource(participant.sender),
            followedAccount = participant.sender,
            allowRemoteFetch = allowRemoteAvatarFetch,
        )
    }
    val trailing: @Composable () -> Unit = {
        ReactionDetailsEmoji(
            participant.emoji,
            participant.reactionMessageIdHex,
            style = MaterialTheme.typography.headlineSmall,
        )
    }
    val colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    if (mine && onRemove != null) {
        ListItem(
            onClick = onRemove,
            modifier = Modifier.fillMaxWidth(),
            shapes = WhiteNoiseListItemDefaults.shapes(),
            colors = colors,
            leadingContent = leading,
            supportingContent = supporting,
            trailingContent = trailing,
            content = headline,
        )
    } else {
        val (profileModifier, profileClick) =
            rememberMeasuredControlClick { origin ->
                appState.presentProfile(appState.npub(participant.sender), origin = origin)
            }
        ListItem(
            onClick = profileClick,
            modifier = Modifier.fillMaxWidth().then(profileModifier),
            shapes = WhiteNoiseListItemDefaults.shapes(),
            colors = colors,
            leadingContent = leading,
            supportingContent = supporting,
            trailingContent = trailing,
            content = headline,
        )
    }
}

/** Renders secondary reactor context without competing with the display name. */
private fun reactionParticipantShortIdentity(
    appState: WhiteNoiseAppState,
    sender: String,
): String = appState.shortNpub(sender).ifBlank { IdentityFormatter.short(sender, prefix = 10, suffix = 8) }

private fun reactionParticipantSupporting(
    mine: Boolean,
    subtitle: String?,
    npub: String,
): (@Composable () -> Unit)? =
    subtitle?.let { text ->
        {
            if (!mine && abbreviatesPublicKey(text, npub)) {
                PublicKeyCopyText(
                    text,
                    npub,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    keyboardFocusable = true,
                )
            } else {
                ReactionParticipantSupportingText(text)
            }
        }
    }

@Composable
@Suppress("FunctionNaming")
private fun ReactionParticipantSupportingText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

private val REACTION_BUBBLE_EDGE_INSET = 12.dp

/** Keeps the card off the screen edges and system bars, like the long-press menu. */
private val ReactionDetailsWindowMargin = 16.dp

/** Compact width on phones; tablets keep a menu-sized card instead of a full-width panel. */
private val ReactionDetailsMaxWidth = 420.dp

/** A message's one-row summary sits above the anchor; a card opening upward clears it to keep the reactions visible. */
internal val ReactionDetailsSummaryClearance = 36.dp

private val ReactionDetailsCardPadding = 12.dp

/** About four and a half rows, so a longer list visibly scrolls inside the compact card. */
private val ReactionDetailsListMaxHeight = 300.dp
private val REACTION_BUBBLE_OVERLAP = 20.dp
