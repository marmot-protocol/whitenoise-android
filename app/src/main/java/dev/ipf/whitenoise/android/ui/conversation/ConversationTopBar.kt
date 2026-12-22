package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RichTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.core.conversationHeaderTitle
import dev.ipf.whitenoise.android.core.selectedChatPresentationTitle
import dev.ipf.whitenoise.android.state.ChatListAvatarSeed
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.adoptableSelectedAvatarAsset
import dev.ipf.whitenoise.android.state.chatMemberNameCached
import dev.ipf.whitenoise.android.state.currentGroupAvatarItem
import dev.ipf.whitenoise.android.state.headerRemoteAvatarFetchBlocked
import dev.ipf.whitenoise.android.state.isPeerSourced
import dev.ipf.whitenoise.android.state.privateContactAvatarSource
import dev.ipf.whitenoise.android.state.selectedAvatarIsPersonPicture
import dev.ipf.whitenoise.android.ui.chats.ConversationSearchTopBar
import dev.ipf.whitenoise.android.ui.common.BrandImpersonationBanner
import dev.ipf.whitenoise.android.ui.common.Explanation
import dev.ipf.whitenoise.android.ui.common.GroupAvatar
import dev.ipf.whitenoise.android.ui.common.HoldClaim
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.common.LocalSearchCollapse
import dev.ipf.whitenoise.android.ui.common.LocalWhiteNoiseHeaderScroll
import dev.ipf.whitenoise.android.ui.common.PeerKeyHeaderActions
import dev.ipf.whitenoise.android.ui.common.PeerKeyWarningCard
import dev.ipf.whitenoise.android.ui.common.PeerKeyWarningState
import dev.ipf.whitenoise.android.ui.common.PreparedGroupAvatarContent
import dev.ipf.whitenoise.android.ui.common.claimsHold
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.rememberPeerKeyWarning
import dev.ipf.whitenoise.android.ui.common.rememberSearchCollapse
import dev.ipf.whitenoise.android.ui.common.searchCollapseHost
import dev.ipf.whitenoise.android.ui.group.disappearingMessagesLabel
import dev.ipf.whitenoise.android.ui.navigation.LocalChatListBesideConversation
import dev.ipf.whitenoise.android.ui.navigation.conversationRouteHeaderMotion
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.testing.performanceTestTag
import dev.ipf.whitenoise.android.ui.theme.Radii
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

internal const val CONVERSATION_TOP_BAR_TAG = "conversation-top-bar"

/** Keeps navigation chrome above playback so starting or stopping media never moves the header. */
@Composable
@Suppress("FunctionNaming")
internal fun ConversationHeaderFrame(
    header: @Composable () -> Unit,
    playbackTransport: @Composable () -> Unit,
) {
    Column(Modifier.conversationRouteHeaderMotion().conversationSettingsHeader()) {
        header()
        playbackTransport()
    }
}

/**
 * The app's own title projection for the header. A cold or cross-account notification open can render
 * before the window title, where the projection would say "Unknown" for a direct message. The title stays
 * blank until the first roster load settles, and while the known peer has neither a cached name nor a
 * cached npub; a settled roster without a peer still reads "Unknown" (#5791).
 */
private fun headerProjectedTitle(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    copy: GroupTitleCopy,
): String {
    val loading = controller.memberRosterLoadTracker.awaitingFirstOutcome
    val title = controller.title(if (loading) copy.copy(unknownTitle = "") else copy)
    val peer = controller.dmNicknamePeerAccount ?: return title
    val unresolved = appState.profiles.chatMemberNameCached(peer) == null && appState.npubForDisplay(peer).isEmpty()
    return if (unresolved) "" else title
}

/** Renders frozen route-owned conversation identity and the active top-bar mode. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("CyclomaticComplexMethod", "FunctionNaming", "LongMethod")
internal fun ConversationTopBar(
    selectionMode: Boolean,
    selectedCount: Int,
    onCloseSelection: () -> Unit,
    searchOpen: Boolean,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    onClearSearch: () -> Unit,
    onCloseSearch: () -> Unit,
    onSearchAction: () -> Unit,
    searchFocusRequester: FocusRequester,
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    groupTitleCopy: GroupTitleCopy,
    openedAsDmHint: Boolean,
    firstFrameAvatar: ChatListAvatarSeed? = null,
    freezeRoutePresentation: Boolean = false,
    openDetailsDescription: String,
    onOpenDetails: () -> Unit,
    onBack: () -> Unit,
    searchFilterAction: @Composable () -> Unit = {},
    searchFilterControls: @Composable () -> Unit = {},
    // Compact-height windows (landscape with the IME open) trade top-bar
    // height back to the transcript and composer while keeping Back, the
    // conversation identity and the details action reachable.
    compactHeight: Boolean = false,
    performanceSelectorsEnabled: Boolean = BuildConfig.ENABLE_PERFORMANCE_TEST_SELECTORS,
    // Optional header shortcuts chosen in Chat header settings; empty keeps the plain header. The slot
    // receives how many buttons fit beside the chat name at this width and font size.
    actions: @Composable RowScope.(capacity: Int) -> Unit = {},
) {
    // MDK 0.10.0 prepares the conversation title inside the live window; fall back to the app's own
    // projection until the first replacement arrives or when the seam has no window. A DM peer's
    // private nickname is Android-owned and outranks both, per [conversationHeaderTitle] (#2766).
    val liveTitle =
        conversationHeaderTitle(
            dmPeerAccountIdHex = controller.dmNicknamePeerAccount,
            contactNickname = appState::contactNickname,
            preparedTitle = selectedChatPresentationTitle(controller.window.header?.selected, groupTitleCopy),
            projectedTitle = { headerProjectedTitle(appState, controller, groupTitleCopy) },
        )
    val liveGroup = controller.group
    val liveAvatarAccount = controller.avatarAccount
    val liveMembersLoaded = controller.membersLoaded
    val liveMemberCount = controller.memberCount
    // Re-snapshot when a reused controller enters a new route transition. The
    // stable `true` key then keeps late hydration frozen for that transition.
    val routeTitle = remember(controller, freezeRoutePresentation) { liveTitle }
    val routeGroup = remember(controller, freezeRoutePresentation) { liveGroup }
    val routeAvatarAccount = remember(controller, freezeRoutePresentation) { liveAvatarAccount }
    val routeMembersLoaded = remember(controller, freezeRoutePresentation) { liveMembersLoaded }
    val routeMemberCount = remember(controller, freezeRoutePresentation) { liveMemberCount }
    val presentedTitle = if (freezeRoutePresentation) routeTitle else liveTitle
    val presentedGroup = if (freezeRoutePresentation) routeGroup else liveGroup
    val presentedAvatarAccount = if (freezeRoutePresentation) routeAvatarAccount else liveAvatarAccount
    val presentedMembersLoaded = if (freezeRoutePresentation) routeMembersLoaded else liveMembersLoaded
    val presentedMemberCount = if (freezeRoutePresentation) routeMemberCount else liveMemberCount
    val liveRow = appState.currentGroupAvatarItem(controller.boundAccountRef, presentedGroup.groupIdHex)
    val currentRow =
        liveRow
            ?.takeIf {
                it.group.avatarUrl == presentedGroup.avatarUrl &&
                    it.group.imageHashHex == presentedGroup.imageHashHex
            }
    val selectedAsset =
        if (freezeRoutePresentation || controller.window.header == null) {
            currentRow?.selectedAvatarAsset
        } else {
            controller.window.header?.let { header ->
                adoptableSelectedAvatarAsset(
                    header.avatarAsset,
                    header.selected.avatarSource,
                    presentedGroup,
                    presentedMemberCount,
                    header.selected.avatar,
                )
            }
        }
    // Only a member's profile picture may animate; a group-owned image always stays still.
    val selectedAssetIsPersonPicture =
        selectedAsset != null &&
            if (freezeRoutePresentation || controller.window.header == null) {
                currentRow?.selectedAvatarIsPersonPicture == true
            } else {
                controller.window.header
                    ?.selected
                    ?.avatarSource
                    ?.isPeerSourced() == true
            }
    val avatarSource =
        if (freezeRoutePresentation || controller.window.header == null) {
            currentRow?.selectedPresentation
        } else {
            controller.window.header?.selected
        }
    val peerSourced = avatarSource?.avatarSource?.isPeerSourced() == true
    val profileOwner = presentedAvatarAccount ?: avatarSource?.peerId?.takeIf { peerSourced }
    val privatePeer =
        profileOwner
            ?.takeIf {
                GroupProjector.lendsPeerAvatar(presentedGroup, presentedMemberCount) &&
                    !GroupProjector.ownsGroupPicture(presentedGroup, selectedAsset, peerSourced)
            }?.let { appState.privateContactAvatarSource(it, controller.boundAccountRef) }
    val hasExplicitSelection = controller.window.header != null || liveRow?.selectedAvatarAsset != null
    val explicitSelectionMissing = hasExplicitSelection && selectedAsset == null
    val avatarGroup = conversationHeaderAvatarGroup(presentedGroup, explicitSelectionMissing)
    val allowHeaderRemoteAvatarFetch =
        conversationHeaderAllowsRemoteAvatar(controller, presentedAvatarAccount, avatarSource?.peerId, peerSourced)
    val (headerWarning, inlineWarning) =
        rememberConversationPeerKeyWarning(appState, controller, presentedAvatarAccount, freezeRoutePresentation)
    val searchCollapse = rememberSearchCollapse(searchOpen && !selectionMode)
    Column(Modifier.searchCollapseHost(searchCollapse)) {
        if (selectionMode) {
            MessageSelectionBar(
                count = selectedCount,
                onClose = onCloseSelection,
            )
        } else if (searchOpen) {
            CompositionLocalProvider(LocalSearchCollapse provides searchCollapse) {
                ConversationSearchTopBar(
                    query = searchQuery,
                    onQueryChange = onSearchQueryChange,
                    onClear = onClearSearch,
                    onClose = onCloseSearch,
                    onSearchAction = onSearchAction,
                    focusRequester = searchFocusRequester,
                    filterAction = searchFilterAction,
                )
            }
            searchFilterControls()
        } else {
            PreparedGroupAvatarContent(
                appState,
                if (allowHeaderRemoteAvatarFetch) listOfNotNull(selectedAsset) else emptyList(),
                controller.boundAccountRef,
                surfaceIdentity = controller,
            ) {
                BoxWithConstraints {
                    // The title's rendered size carries both the system font scale and the app's text size.
                    val titleScale =
                        with(LocalDensity.current) {
                            MaterialTheme.typography.titleMedium.fontSize
                                .toDp()
                        } /
                            BASE_TITLE_SIZE
                    val shortcutCapacity = conversationHeaderShortcutCapacity(maxWidth, titleScale)
                    TopAppBar(
                        modifier = Modifier.testTag(CONVERSATION_TOP_BAR_TAG),
                        expandedHeight =
                            if (compactHeight) {
                                compactTopBarHeightFor(LocalDensity.current.fontScale)
                            } else {
                                TopAppBarDefaults.TopAppBarExpandedHeight
                            },
                        title = {
                            val timerClaim = remember { HoldClaim() }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .clip(RoundedCornerShape(Radii.md))
                                        // The reader speaks the chat name and member line, then offers Details.
                                        .explainOnLongPress(
                                            Explanation(
                                                openDetailsDescription,
                                                stringResource(R.string.explanation_conversation_header_details),
                                            ),
                                            // A hold that reaches the timer line belongs to its tooltip alone.
                                            holdClaim = timerClaim,
                                        ).clickable(
                                            onClickLabel = openDetailsDescription,
                                            role = Role.Button,
                                            onClick = onOpenDetails,
                                        ).performanceTestTag(
                                            PerformanceTestTags.OPEN_GROUP_DETAILS,
                                            enabled = performanceSelectorsEnabled,
                                        ).semantics(mergeDescendants = true) { heading() },
                            ) {
                                // The fallback monogram stays visible but would read as initials before the chat name.
                                Box(Modifier.testTag("conversation.header.avatar").clearAndSetSemantics {}) {
                                    GroupAvatar(
                                        appState = appState,
                                        group = avatarGroup,
                                        title = presentedTitle,
                                        seed = presentedAvatarAccount ?: presentedGroup.groupIdHex,
                                        size = if (compactHeight) 28.dp else 40.dp,
                                        fallbackPictureUrl =
                                            privatePeer ?: presentedAvatarAccount
                                                ?.takeUnless { explicitSelectionMissing }
                                                ?.let(appState::avatarUrl),
                                        firstFrameAvatar = firstFrameAvatar,
                                        accountRef = controller.boundAccountRef,
                                        durableAvatar = selectedAsset,
                                        durableAvatarIsPersonPicture =
                                            selectedAssetIsPersonPicture ||
                                                avatarSource?.avatarSource?.isPeerSourced() == true,
                                        followedAccount = presentedAvatarAccount?.takeIf { controller.isDm },
                                        profileOwner = profileOwner,
                                        allowRemoteFetch = allowHeaderRemoteAvatarFetch,
                                    )
                                }
                                Column(
                                    verticalArrangement = Arrangement.spacedBy(CONVERSATION_TITLE_LINE_SPACING_DP.dp),
                                ) {
                                    ConversationHeaderTitleRow(
                                        title = presentedTitle,
                                        dmPeerAccountIdHex = presentedAvatarAccount?.takeIf { controller.isDm },
                                    )
                                    val membersSubtitle =
                                        if (
                                            shouldShowConversationMembersSubtitle(
                                                membersLoaded = presentedMembersLoaded,
                                                openedAsDmHint = openedAsDmHint,
                                                groupName = presentedGroup.name,
                                                memberCount = presentedMemberCount,
                                            )
                                        ) {
                                            conversationMembersLabel(presentedMemberCount)
                                        } else {
                                            null
                                        }
                                    val disappearingSecs = presentedGroup.disappearingMessageSecs
                                    val showTimer = disappearingSecs > 0uL
                                    val timerLabel = disappearingMessagesLabel(disappearingSecs)
                                    val hasAgentMembers =
                                        conversationHasKnownAgentMember(
                                            isDm = controller.isDm,
                                            members = controller.members,
                                            selfAccountIdHex = controller.conversationAccountIdHex,
                                            knownAgents = LocalKnownAgentAccounts.current,
                                        )
                                    if (membersSubtitle != null || hasAgentMembers || showTimer) {
                                        val labelStyle = MaterialTheme.typography.labelSmall
                                        val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
                                        val subtitleRow: @Composable () -> Unit = {
                                            ConversationHeaderSubtitleRow(
                                                membersSubtitle = membersSubtitle,
                                                hasAgentMembers = hasAgentMembers,
                                                showTimer = showTimer,
                                                labelStyle = labelStyle,
                                                labelColor = labelColor,
                                            ) {
                                                HeaderTimerBadge(timerLabel, labelStyle, labelColor)
                                            }
                                        }
                                        if (showTimer) {
                                            val timerTooltipState = rememberTooltipState(isPersistent = true)
                                            val timerTooltipText = stringResource(R.string.disappearing_tooltip_text)
                                            val showTooltipOnce =
                                                remember(controller.group.groupIdHex) {
                                                    !appState.disappearingTooltipShown
                                                }
                                            if (showTooltipOnce) {
                                                LaunchedEffect(controller.group.groupIdHex) {
                                                    appState.markDisappearingTooltipShown()
                                                    timerTooltipState.show()
                                                }
                                            }
                                            val tooltipWindowHeight =
                                                LocalWindowInfo.current.containerSize.height
                                            val tooltipMaxHeight =
                                                with(LocalDensity.current) {
                                                    tooltipWindowHeight.toDp()
                                                }
                                            TooltipBox(
                                                positionProvider =
                                                    TooltipDefaults.rememberTooltipPositionProvider(
                                                        TooltipAnchorPosition.Above,
                                                    ),
                                                tooltip = {
                                                    RichTooltip(
                                                        modifier =
                                                            Modifier
                                                                .testTag("conversation.timer.tooltip")
                                                                .heightIn(max = tooltipMaxHeight),
                                                    ) {
                                                        // Repeats the full duration the header may shorten.
                                                        Column(
                                                            modifier =
                                                                Modifier
                                                                    .testTag("conversation.timer.tooltip.text")
                                                                    .fadingVerticalScroll(rememberScrollState()),
                                                        ) {
                                                            Text(timerTooltipText)
                                                            Text(timerLabel)
                                                        }
                                                    }
                                                },
                                                state = timerTooltipState,
                                                modifier = Modifier.claimsHold(timerClaim),
                                                content = subtitleRow,
                                            )
                                        } else {
                                            subtitleRow()
                                        }
                                    }
                                }
                            }
                        },
                        navigationIcon = { ConversationHeaderBackButton(onBack) },
                        actions = { PeerKeyHeaderActions(headerWarning, shortcutCapacity, actions) },
                        scrollBehavior = LocalWhiteNoiseHeaderScroll.current,
                        colors =
                            TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.surface,
                                scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                            ),
                    )
                }
            }
            ConversationHeaderImpersonationBanner(appState, controller, presentedAvatarAccount)
            PeerKeyWarningCard(inlineWarning, controller.group.groupIdHex.takeIf { controller.inviteBlocksHistory })
        }
    }
}

/** Use one route-owned notice, with the triangle reserved for missing keys in confirmed joined chats. */
@Composable
private fun rememberConversationPeerKeyWarning(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    peer: String?,
    frozen: Boolean,
): Pair<PeerKeyWarningState?, PeerKeyWarningState?> {
    if (frozen) return null to null
    val warning =
        rememberPeerKeyWarning(
            appState,
            controller.boundAccountRef,
            controller.group.groupIdHex,
            peer?.takeIf { controller.isDm },
        )
    val joined = !controller.inviteBlocksHistory && controller.group.selfMembership == SelfMembershipFfi.MEMBER
    return if (warning?.missing == true && joined) warning to null else null to warning
}

/** Clears group avatar fields when an authoritative explicit selection has no asset. */
private fun conversationHeaderAvatarGroup(
    group: dev.ipf.marmotkit.AppGroupRecordFfi,
    explicitSelectionMissing: Boolean,
): dev.ipf.marmotkit.AppGroupRecordFfi {
    if (!explicitSelectionMissing) return group
    return group.copy(avatarUrl = null, imageHashHex = null)
}

/** Fails closed for header remote avatar fetches on pending/unresolved invites and blocked peers. */
internal fun conversationHeaderAllowsRemoteAvatar(
    controller: ConversationController,
    presentedAvatarAccount: String?,
    sourcePeerId: String?,
    peerSourced: Boolean,
): Boolean {
    val peerSourcedAccount = sourcePeerId?.takeIf { peerSourced }
    return !controller.headerRemoteAvatarFetchBlocked(presentedAvatarAccount) &&
        (peerSourcedAccount == null || !controller.headerRemoteAvatarFetchBlocked(peerSourcedAccount))
}

private const val CONVERSATION_TITLE_LINE_SPACING_DP = -2

// Material's titleMedium size at 100% text size.
private val BASE_TITLE_SIZE = 16.dp

/**
 * Gives this element its own pointer target. Compose prefers a direct hit to a neighbour's widened touch area, so a
 * press on the chat name stays the title's rather than reaching the timer line just below.
 */
internal fun Modifier.directHitTarget(): Modifier = pointerInput(Unit) {}

/** The header's member count: the viewer alone, one member, or the count in the locale's plural form. */
@Composable
private fun conversationMembersLabel(count: Int): String =
    when (count) {
        0 -> stringResource(R.string.just_you)
        1 -> stringResource(R.string.one_member)
        else -> pluralStringResource(R.plurals.members_count, count, count)
    }

/**
 * Back navigation icon for the conversation top app bar. Beside the chat list the list is the way back,
 * so the arrow is left out and the title starts at the bar's edge (#3685).
 */
@Suppress("FunctionNaming")
@Composable
private fun ConversationHeaderBackButton(onBack: () -> Unit) {
    if (LocalChatListBesideConversation.current) return
    IconButton(onClick = onBack) {
        Icon(
            painterResource(R.drawable.ic_arrow_back),
            contentDescription = stringResource(R.string.back),
        )
    }
}

/** Shows the impersonation caution callout below the header in open DMs with suspected brand impersonators. */
@Suppress("FunctionNaming")
@Composable
private fun ConversationHeaderImpersonationBanner(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    peerAccountId: String?,
) {
    val peer = peerAccountId?.takeIf { controller.isDm && !controller.group.pendingConfirmation } ?: return
    val profile = appState.userProfileCached(peer)
    val publishedName =
        profile?.displayName?.takeIf { it.isNotBlank() }
            ?: profile?.name?.takeIf { it.isNotBlank() }
    if (!OfficialAccounts.isSuspectedBrandImpersonator(peer, publishedName, profile?.nip05)) return
    BrandImpersonationBanner(
        modifier =
            Modifier.padding(
                horizontal = WhiteNoiseSpacing.NoticeHorizontalInset,
                vertical = WhiteNoiseSpacing.NoticeVerticalInset,
            ),
    )
}

/** Read-only disappearing-messages indicator inside the header's chat-details tap target. */
@Composable
@Suppress("FunctionNaming")
private fun HeaderTimerBadge(
    label: String,
    labelStyle: TextStyle,
    labelColor: Color,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            painterResource(R.drawable.ic_timer),
            contentDescription = null,
            modifier = Modifier.size(12.dp).testTag("conversation.header.timer"),
            tint = labelColor,
        )
        // A new timer rolls in under the old one when the duration changes.
        AnimatedContent(
            targetState = label,
            transitionSpec = {
                (slideInVertically { it } + fadeIn()).togetherWith(slideOutVertically { -it } + fadeOut())
            },
            label = "header-timer-label",
        ) { shown ->
            // A timer too long for the header ends in an ellipsis — its tooltip shows the full duration.
            Text(
                shown,
                style = labelStyle,
                color = labelColor,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
