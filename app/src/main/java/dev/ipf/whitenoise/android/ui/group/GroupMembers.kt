package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.PeoplePickerRanking
import dev.ipf.whitenoise.android.core.matchesFullNpubShape
import dev.ipf.whitenoise.android.core.nameSearchNeedle
import dev.ipf.whitenoise.android.core.withoutAccents
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.accountDisplayNameCachedOrNull
import dev.ipf.whitenoise.android.state.cachedNpub
import dev.ipf.whitenoise.android.state.cachedUnnamedTitle
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.chats.newchat.personKeyPlacement
import dev.ipf.whitenoise.android.ui.common.PersonAvatar
import dev.ipf.whitenoise.android.ui.common.PublicKeyCopyText
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseEmptyState
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseEntityPickerSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetInset
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTerminalBottomSheet
import dev.ipf.whitenoise.android.ui.common.abbreviatesPublicKey
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.rememberPickerKeys
import dev.ipf.whitenoise.android.ui.conversation.rememberRosterPicture
import dev.ipf.whitenoise.android.ui.testing.exposePerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Member rows are rendered in [Column] containers, so Compose would otherwise
 * identify each child by position. Key each row by member identity so menu and
 * avatar state move with the member when invite/profile churn re-sorts the list.
 */
@Composable
internal fun GroupMemberIdentityRows(
    members: List<AppGroupMemberRecordFfi>,
    content: @Composable (index: Int, member: AppGroupMemberRecordFfi) -> Unit,
) {
    members.forEachIndexed { index, member ->
        key(member.memberIdHex) {
            content(index, member)
        }
    }
}

/**
 * The eligible [candidates] that match [query], names before keys (#4480).
 *
 * A row matches when its display name, npub or hex key contains the query,
 * ignoring case, and ignoring accents in names. Matches rank by [PeoplePickerRanking]: exact name, name
 * prefix, name substring, then rows whose only hit is a key, including a key
 * shown as the fallback name. Generated labels match below authored names. Eligibility stays
 * with the caller. A blank query keeps every candidate in its input order.
 */
internal fun rankedTransferAdminCandidates(
    query: String,
    candidates: List<AppGroupMemberRecordFfi>,
    displayName: (AppGroupMemberRecordFfi) -> String,
    npub: (String) -> String,
    hasRealName: (String) -> Boolean,
): List<AppGroupMemberRecordFfi> {
    val needle = query.trim()
    if (needle.isEmpty()) return candidates
    val nameNeedle = nameSearchNeedle(needle)
    return PeoplePickerRanking.ranked(candidates) { member ->
        val name = displayName(member)
        val plainName = withoutAccents(name)
        val memberNpub = npub(member.memberIdHex)
        val nameIsKey = PeoplePickerRanking.isKeyLabel(name, memberNpub, member.memberIdHex)
        val authoredName = hasRealName(member.memberIdHex) && !nameIsKey
        val authoredNames = if (authoredName) listOf(plainName) else emptyList()
        PeoplePickerRanking.nameTier(nameNeedle, authoredNames, ignoreCase = true)
            ?: PeoplePickerRanking.Tier.OtherMatch.takeIf {
                !nameIsKey && plainName.contains(nameNeedle, ignoreCase = true)
            }
            ?: PeoplePickerRanking.Tier.KeyOnly.takeIf {
                (nameIsKey && name.contains(needle, ignoreCase = true)) ||
                    memberNpub.contains(needle, ignoreCase = true) ||
                    member.memberIdHex.contains(needle, ignoreCase = true)
            }
    }
}

/** Management and sole-admin leave both read the current roster, including role-only changes. */
@Composable
internal fun TransferAdminSheet(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    busy: Boolean,
    onPick: (AppGroupMemberRecordFfi) -> Unit,
    onDismiss: () -> Unit,
) {
    key(controller, appState, appState.activeAccountRef, appState.runtimeGeneration) {
        appState.showTransferAdminPicker(
            description = stringResource(R.string.transfer_admin_picker_subtitle),
            candidates = controller::transferAdminCandidates,
            onPick = onPick,
            onDismiss = onDismiss,
        ) { member, index, count, pick ->
            val memberName = controller.memberDisplayName(member)
            val keys = transferAdminKeyPlacement(controller, appState, member, memberName)
            val picture = rememberRosterPicture(member.memberIdHex, controller.memberAvatarUrl(member), controller)
            PersonRow(
                title = memberName,
                subtitle = keys.subtitle,
                avatarSeed = member.memberIdHex,
                avatarUrl = picture.url,
                avatarImage = picture.image,
                index = index,
                count = count,
                followedAccount = member.memberIdHex,
                officialAccount = member.memberIdHex,
                enabled = !busy,
                onClick = pick,
                publicKey = keys.publicKey,
                publicKeyInTitle = keys.inTitle,
                avatarDomain = AvatarImageLoader.publicProfiles(),
                allowRemoteAvatarFetch = picture.allowed,
                modifier = Modifier.testTag("entity.choice.${member.memberIdHex}"),
            )
        }
    }
}

/**
 * A transfer-admin row's nickname, hinted, published or local account name, or null when only a generated name or
 * the key labels [accountIdHex]. Row labels and ranking both read this, so the name tier follows what is shown.
 */
internal fun WhiteNoiseAppState.transferAdminAuthoredName(accountIdHex: String): String? =
    contactNickname(accountIdHex) ?: profiles.accountDisplayNameCachedOrNull(accountIdHex)

/** Ranks [eligible] members for [query], using the pasted [key] for its [resolved] member and [encoded] npubs. */
private fun WhiteNoiseAppState.rankedTransferAdminCandidates(
    query: String,
    eligible: List<AppGroupMemberRecordFfi>,
    resolved: String?,
    key: String,
    encoded: Map<String, String>,
): List<AppGroupMemberRecordFfi> =
    rankedTransferAdminCandidates(
        query = query,
        candidates = eligible,
        displayName = { transferAdminAuthoredName(it.memberIdHex) ?: profiles.cachedUnnamedTitle(it.memberIdHex) },
        hasRealName = { transferAdminAuthoredName(it) != null },
        npub = { hex ->
            if (hex.equals(resolved, ignoreCase = true)) key else encoded[hex] ?: profiles.cachedNpub(hex).orEmpty()
        },
    )

/** Search only eligible members. A delayed profile or local nickname edit can change the order under a held query. */
@Composable
internal fun WhiteNoiseAppState.showTransferAdminPicker(
    description: String,
    candidates: () -> List<AppGroupMemberRecordFfi>,
    onPick: (AppGroupMemberRecordFfi) -> Unit,
    onDismiss: () -> Unit,
    whileOpen: @Composable (isOpen: () -> Boolean) -> Unit = {},
    row: @Composable (AppGroupMemberRecordFfi, Int, Int, () -> Unit) -> Unit,
) {
    val search = rememberSaveable { mutableStateOf("") }
    val eligible = remember(candidates) { derivedStateOf(candidates) }.value
    LaunchedEffect(this, eligible) { requestProfiles(eligible.map { it.memberIdHex }) }
    // A named member may have no cached npub. Resolve a complete pasted key through the roster's off-main reader.
    val query = search.value.trim()
    val key = query.takeIf(::matchesFullNpubShape).orEmpty()
    val resolution = rememberGroupMemberSearchResolution(key, this, owner = search, retry = 0)
    val resolved = resolution.hex
    val needsKeys = query.isNotEmpty() && (key.isEmpty() || resolution.canRetry)
    val ids = remember(eligible) { eligible.map { it.memberIdHex } }
    val encoded = rememberPickerKeys(activeAccountRef, ids, needsKeys)
    val filtered =
        remember(query, eligible, profileRevisionForCompose, resolved, encoded, accounts) {
            rankedTransferAdminCandidates(query, eligible, resolved, key, encoded)
        }
    WhiteNoiseEntityPickerSheet(
        search = search,
        title = stringResource(R.string.transfer_admin_picker_title),
        description = description,
        searchTag = "entity.search",
        onDismiss = onDismiss,
    ) { terminal ->
        if (terminal.acceptsPendingResult) whileOpen { terminal.acceptsPendingResult }
        WhiteNoiseLazyColumn(
            modifier =
                Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
                    .testTag("entity.list")
                    .semantics { collectionInfo = CollectionInfo(filtered.size, 1) },
            contentPadding = PaddingValues(vertical = WhiteNoiseSpacing.Related),
        ) {
            if (filtered.isEmpty()) {
                item {
                    val message = if (eligible.isEmpty()) R.string.transfer_admin_no_candidates else R.string.no_matches
                    WhiteNoiseEmptyState(stringResource(message))
                }
            }
            itemsIndexed(filtered, key = { _, member -> member.memberIdHex }) { index, member ->
                row(member, index, filtered.size) {
                    terminal.close {
                        // The roster can change while Material hides the sheet.
                        val current = candidates().firstOrNull { it.memberIdHex == member.memberIdHex }
                        if (current != null) onPick(current) else onDismiss()
                    }
                }
            }
        }
    }
}

private fun soleAdminEmptyPickerTag(empty: Boolean): Modifier =
    if (empty) {
        Modifier.testTag("sole-admin-delete-picker-empty").exposePerformanceTestTags()
    } else {
        Modifier
    }

/**
 * Choose a successor before deleting a group as its sole admin (#1131).
 * The chat list resolves identity through [appState] without a conversation controller.
 */
@Composable
// The member list and selection completion share one sheet terminal-motion lifetime.
@Suppress("LongMethod", "FunctionNaming")
internal fun SoleAdminDeletePicker(
    candidates: List<AppGroupMemberRecordFfi>,
    appState: WhiteNoiseAppState,
    onPick: (AppGroupMemberRecordFfi) -> Unit,
    onDismiss: () -> Unit,
) {
    WhiteNoiseTerminalBottomSheet(
        onDismiss = onDismiss,
        modifier = soleAdminEmptyPickerTag(candidates.isEmpty()),
        ownerKey = Triple(appState, appState.activeAccountRef, appState.runtimeGeneration),
    ) { terminal ->
        WhiteNoiseSheetHeader(stringResource(R.string.transfer_admin_picker_title))
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WhiteNoiseSheetInset)
                .padding(bottom = WhiteNoiseSpacing.FormField),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.transfer_admin_picker_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(
                Modifier.fillMaxWidth().heightIn(max = 360.dp).fadingVerticalScroll(rememberScrollState()),
            ) {
                GroupMemberIdentityRows(candidates) { _, member ->
                    val title = appState.displayName(member.memberIdHex)
                    val npub = appState.npubForDisplay(member.memberIdHex)
                    val titleIsKey = abbreviatesPublicKey(title, npub)
                    Row(
                        modifier = soleAdminRowModifier { terminal.close(member, onPick) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PersonAvatar(
                            title = title,
                            seed = member.memberIdHex,
                            size = WhiteNoiseSizes.AvatarCompact,
                            pictureUrl = appState.contactAvatarSource(member.memberIdHex),
                            followedAccount = member.memberIdHex,
                            allowRemoteFetch = appState.allowsRemoteMemberAvatar(member.memberIdHex),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            if (titleIsKey) {
                                PublicKeyCopyText(title, npub)
                            } else {
                                EmojiLabel(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                PublicKeyCopyText(
                                    appState.shortNpub(member.memberIdHex),
                                    npub,
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun transferAdminKeyPlacement(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    member: AppGroupMemberRecordFfi,
    memberName: String,
) = personKeyPlacement(
    title = memberName,
    subtitle = controller.memberSubtitle(member).takeIf { it.isNotBlank() },
    npub = appState.npubForDisplay(member.memberIdHex),
)

private fun soleAdminRowModifier(onClick: () -> Unit): Modifier =
    Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(vertical = 10.dp)

private fun WhiteNoiseAppState.allowsRemoteMemberAvatar(memberIdHex: String): Boolean =
    !runtimeMirrors.blocks.isBlockedOrUnresolved(activeAccountRef, memberIdHex)
