package dev.ipf.whitenoise.android.ui.conversation.share

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ProfileLink
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.state.isSenderBlockedInMirror
import dev.ipf.whitenoise.android.state.openingProfile
import dev.ipf.whitenoise.android.state.resolveNpubForDisplay
import dev.ipf.whitenoise.android.ui.common.FollowedPersonAvatarFrame
import dev.ipf.whitenoise.android.ui.common.PersonAvatar
import dev.ipf.whitenoise.android.ui.common.PublicKeyCopyText
import dev.ipf.whitenoise.android.ui.common.allowedAvatarSource
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationEmbedCard
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationEmbedIconDisc
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMessageMetrics
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes

/**
 * A shared Nostr user — the actionable, identity-native counterpart to a phone
 * contact. Carries the `npub` (what a recipient acts on) and an optional
 * display name for the card header. Kept out of the send path so a structured
 * profile message can replace the `nostr:` text reference later.
 */
internal data class SharedUser(
    val npub: String,
    val name: String?,
)

/**
 * Returns the unambiguous whole-body shape used by the share-a-user flow.
 * The reference is intentionally the only line so authored prose cannot be
 * mistaken for a display name by the receiver.
 */
internal fun formatUserShareText(npub: String): String = "nostr:$npub"

/**
 * Recognizes a user-share message only when the whole body is one `npub`
 * reference. Any additional non-empty line makes the body ordinary message
 * text so user-authored prose cannot be relabeled as a card title.
 */
internal fun parseSharedUserFromText(text: String): SharedUser? {
    val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.size != 1) return null
    val refLine = lines.single()
    if (!refLine.startsWith("npub1", ignoreCase = true) && !refLine.startsWith("nostr:npub1", ignoreCase = true)) {
        return null
    }
    val npub = ProfileLink.parse(refLine)?.npub ?: return null
    return SharedUser(npub = npub, name = null)
}

/** Produces a display-only identity summary without changing the actionable full npub. */
private fun shortNpub(npub: String): String = if (npub.length > 20) "${npub.take(12)}…${npub.takeLast(5)}" else npub

/** Whether a shared-user card may fetch a remote avatar for [sharedUserAccountIdHex] inside [controller]. */
internal fun sharedUserAvatarRemoteFetchAllowed(
    controller: ConversationController,
    messageSenderPubkeyHex: String,
    sharedUserAccountIdHex: String?,
): Boolean =
    !controller.automaticMediaBlockedFor(messageSenderPubkeyHex) &&
        (sharedUserAccountIdHex == null || !controller.isSenderBlockedInMirror(sharedUserAccountIdHex))

/**
 * Resolves and sends shared contacts sequentially in picker selection order without crossing the
 * FFI on Main, entering composer edit mode, or consuming an unrelated pending reply.
 */
internal fun sendSharedUsers(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    candidates: List<RecipientSearch.Candidate>,
    onReveal: () -> Unit,
) {
    if (candidates.isEmpty()) return
    val accountRef = appState.activeAccountRef
    val runtime = appState.runtimeGeneration
    val groupIdHex = controller.group.groupIdHex
    appState.launchMutation {
        val npubs =
            candidates.mapNotNull { candidate ->
                val canonical =
                    candidate.npub.takeIf { it.startsWith("npub1") }
                        ?: appState.resolveNpubForDisplay(candidate.accountIdHex)
                canonical.takeIf(String::isNotBlank)
            }
        if (
            appState.activeAccountRef != accountRef ||
            appState.runtimeGeneration != runtime ||
            controller.group.groupIdHex != groupIdHex
        ) {
            return@launchMutation
        }
        npubs.forEach { npub ->
            appState.launchMutation {
                controller.send(
                    formatUserShareText(npub),
                    onAccepted = onReveal,
                    consumeReply = false,
                    allowEdit = false,
                )
            }
        }
    }
}

/** Resolves and renders a shared-user card inside a conversation bubble with remote-avatar gating. */
@Composable
@Suppress("FunctionNaming")
internal fun ConversationSharedUserCard(
    user: SharedUser,
    messageSenderPubkeyHex: String,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    showViewAction: Boolean,
) {
    val accountIdHex = appState.accountIdHexForMention(user.npub)
    UserMessageBubble(
        user = user,
        onOpen = { controller.openingProfile { appState.presentProfile(user.npub) } },
        displayName = accountIdHex?.let { appState.displayName(it) },
        pictureUrl = accountIdHex?.let { appState.contactAvatarSource(it) },
        followedAccount = accountIdHex,
        showViewAction = showViewAction,
        allowRemoteFetch = sharedUserAvatarRemoteFetchAllowed(controller, messageSenderPubkeyHex, accountIdHex),
    )
}

/**
 * Renders one unambiguous shared-user reference as an actionable profile card.
 *
 * [displayName] and [pictureUrl] come from the reader's own resolution of the npub, so a shared
 * contact reads like a person rather than a key. The truncated npub stays on the card whenever a
 * name is shown: a display name is self-asserted and could be anyone's, so it never replaces the
 * identity the recipient would act on. [followedAccount] is the same person's key in hex, for the followed badge.
 * The card hugs its identity up to the rich-content width. [showViewAction] is false when the message footer carries
 * the "View profile" action beside the time, so the card holds only the person.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun UserMessageBubble(
    user: SharedUser,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    displayName: String? = null,
    pictureUrl: String? = null,
    followedAccount: String? = null,
    showViewAction: Boolean = true,
    allowRemoteFetch: Boolean = true,
) {
    val shortened = shortNpub(user.npub)
    val resolvedName =
        (displayName ?: user.name)
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it != shortened && it != user.npub }
    val title = resolvedName ?: shortened
    val effectivePictureUrl = allowedAvatarSource(pictureUrl, allowRemoteFetch)
    ConversationEmbedCard(
        modifier = modifier.widthIn(max = ConversationMessageMetrics.RichContentCanvasWidth),
        onClick = onOpen,
    ) {
        Row(
            modifier = Modifier.padding(Dimens.spaceSm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (resolvedName != null || effectivePictureUrl != null) {
                PersonAvatar(
                    title,
                    user.npub,
                    UserShareAvatarSize,
                    effectivePictureUrl,
                    followedAccount = followedAccount,
                    allowRemoteFetch = allowRemoteFetch,
                )
            } else {
                // An unresolved reference gets a neutral glyph: an initial taken from "npub1"
                // would read as a name the sender never supplied.
                FollowedPersonAvatarFrame(followedAccount, UserShareAvatarSize) {
                    ConversationEmbedIconDisc(painterResource(R.drawable.ic_person))
                }
            }
            Spacer(Modifier.width(Dimens.spaceSm + Dimens.spaceXs))
            Column {
                UserShareIdentity(title, shortened, resolvedName, user.npub)
                if (showViewAction) UserShareViewAction(color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

/** Avatar size for the compact person card; two identity lines fit beside it without extra height. */
private val UserShareAvatarSize = WhiteNoiseSizes.AvatarCompact

/** Test tag of the "View profile" action when the message footer carries it. */
internal const val SHARED_USER_FOOTER_ACTION_TAG = "shared-user-footer"

/**
 * The "View profile" label: plain inside the card, or a tappable action beside the time when [onClick] is set.
 * The footer form takes the bubble's content color, since primary matches the sent bubble in the monochrome theme.
 */
@Composable
@Suppress("FunctionNaming")
internal fun UserShareViewAction(
    color: Color = LocalContentColor.current,
    onClick: (() -> Unit)? = null,
) {
    Text(
        stringResource(R.string.share_user_view),
        modifier =
            if (onClick != null) {
                Modifier.testTag(SHARED_USER_FOOTER_ACTION_TAG).clickable(role = Role.Button, onClick = onClick)
            } else {
                Modifier
            },
        style = MaterialTheme.typography.labelMedium,
        color = color,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * The card's name and key lines. The shortened key, as the subtitle or the nameless title, copies the whole [npub]
 * on its own tap, while the rest of the card still opens the profile (#3565).
 */
@Composable
@Suppress("FunctionNaming")
private fun UserShareIdentity(
    title: String,
    shortened: String,
    resolvedName: String?,
    npub: String,
) {
    if (resolvedName == null) {
        PublicKeyCopyText(
            title,
            npub,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    } else {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        PublicKeyCopyText(
            shortened,
            npub,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
