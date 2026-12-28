package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.LookedUpPictures
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseListItemDefaults
import dev.ipf.whitenoise.android.ui.common.WithPicturePermission
import dev.ipf.whitenoise.android.ui.search.GlobalPersonRow

/**
 * Inline chat-list search result for a pasted Nostr identifier (#344). Renders
 * the resolve lifecycle: an offer that names the domain a typed address would
 * contact (#6093); a spinner while that lookup is in flight; once
 * resolved, either the existing 1:1 chat row (when the active account already
 * has a DM with the resolved key — tapping opens that conversation directly,
 * issue #344 step 2) or an "open profile" row (no existing chat — tapping
 * routes into the shared profile sheet, which surfaces the Start-chat
 * affordance, step 3); or an inline error on failure, with a retry for a failed
 * lookup. Plain-text queries never
 * reach here — they keep filtering the list as before.
 */
@Composable
internal fun ChatListIdentifierResult(
    lookup: ChatListIdentifierLookup,
    appState: WhiteNoiseAppState,
    accountRef: String?,
    existingDirectChat: (String) -> ChatListItem?,
    onOpenChat: (ChatListItem) -> Unit,
    onOpenProfile: (String) -> Unit,
) {
    when (val resolution = lookup.resolution) {
        IdentifierResolution.None -> Unit
        is IdentifierResolution.LookupOffered -> AddressLookupOffer(resolution.domain, lookup::lookUp)
        IdentifierResolution.Resolving ->
            Row(
                modifier = Modifier.identifierStatus(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(
                    stringResource(R.string.chat_list_search_resolving),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        is IdentifierResolution.Resolved -> {
            // Surface the existing 1:1 chat as the top result so a single tap
            // opens the conversation (issue #344 step 2). existingDirectChat
            // reads snapshot-backed projected items, so this recomposes if the
            // chat list lands the DM after the npub already resolved. Only when
            // there is no existing DM do we fall back to the profile preview /
            // Start-chat path (step 3).
            val existing = existingDirectChat(resolution.npub)
            if (existing != null) {
                ChatRow(
                    item = existing,
                    appState = appState,
                    accountRef = accountRef,
                    onClick = { onOpenChat(existing) },
                    onOpenProfile = onOpenProfile,
                )
            } else {
                val accountIdHex = resolution.accountIdHex
                WithPicturePermission(LookedUpPictures) {
                    GlobalPersonRow(
                        npub = resolution.npub,
                        displayName =
                            appState.contactNicknameFor(accountRef, accountIdHex)
                                ?: appState.networkDisplayNameOrNull(accountIdHex),
                        pictureUrl = appState.contactAvatarSource(accountIdHex, accountRef),
                        followedAccount = accountIdHex,
                        onOpen = onOpenProfile,
                    )
                }
            }
        }
        is IdentifierResolution.Failed -> FailedIdentifier(resolution, lookup::lookUp)
    }
}

/** Names the [domain] a typed address would contact; nothing is sent before [onLookUp]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddressLookupOffer(
    domain: String,
    onLookUp: () -> Unit,
) {
    ListItem(
        onClick = onLookUp,
        shapes = WhiteNoiseListItemDefaults.shapes(),
        modifier = Modifier.testTag(CHAT_LIST_ADDRESS_LOOKUP_TAG),
        leadingContent = { Icon(painterResource(R.drawable.ic_language), contentDescription = null) },
    ) {
        Text(stringResource(R.string.user_search_address_action, domain))
    }
}

/** States why nothing was found. Retry sits below the message, so neither is squeezed at large text. */
@Composable
private fun FailedIdentifier(
    failure: IdentifierResolution.Failed,
    onRetry: () -> Unit,
) {
    Row(
        modifier = Modifier.identifierStatus(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            painterResource(R.drawable.ic_error),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(20.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(
                failure.arg
                    ?.let { stringResource(failure.messageRes, it) }
                    ?: stringResource(failure.messageRes),
                color = MaterialTheme.colorScheme.error,
            )
            if (failure.canRetry) {
                TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
            }
        }
    }
}

/** Status rows replace the tapped row, so a screen reader hears each one without moving to it. */
private fun Modifier.identifierStatus(): Modifier =
    fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 14.dp)
        .semantics { liveRegion = LiveRegionMode.Polite }

internal const val CHAT_LIST_ADDRESS_LOOKUP_TAG = "chats.search.addressLookup"
