@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.account.StartingAccount
import dev.ipf.whitenoise.android.ui.account.StartingAccountIndicator
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.IdentityHeader
import dev.ipf.whitenoise.android.ui.common.IdentityName
import dev.ipf.whitenoise.android.ui.common.LocalReadyPeople
import dev.ipf.whitenoise.android.ui.common.LocalWhiteNoiseHeaderScroll
import dev.ipf.whitenoise.android.ui.common.NameWithReadyToChat
import dev.ipf.whitenoise.android.ui.common.OfficialAccountTrustStatus
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.shapedPressFeedback
import dev.ipf.whitenoise.android.ui.common.shapedTouchTarget
import dev.ipf.whitenoise.android.ui.common.whiteNoiseVerticalScroll
import dev.ipf.whitenoise.android.ui.settings.CopyablePublicKey
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsBottomAction
import dev.ipf.whitenoise.android.ui.settings.SettingsContour
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.settings.rememberMeasuredContourClick
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Prototype Person Profile chrome consumes real identity/relationship state and leaves every mutation to its owner.
 *
 * [fromGroup] marks a profile opened from inside a group: the relationship rows then carry the Profile Actions
 * heading that separates them from the group-scoped moderation block supplied through [adminActions].
 */
@Suppress("FunctionNaming", "LongMethod", "LongParameterList", "CyclomaticComplexMethod")
@Composable
internal fun PersonProfileContent(
    person: PersonProfilePresentation,
    scroll: ScrollState,
    follow: ProfileFollowRowState,
    busy: Boolean,
    fromGroup: Boolean,
    canPromote: Boolean,
    showSharedGroups: Boolean,
    copied: Boolean,
    onBack: () -> Unit,
    onMessage: () -> Unit,
    onFollow: () -> Unit,
    onPrivateDetails: () -> Unit,
    onStartGroup: () -> Unit,
    onGroupEntry: () -> Unit,
    onAddToGroup: () -> Unit = onGroupEntry,
    onPromote: () -> Unit,
    onCopy: () -> Unit,
    onAvatar: () -> Unit,
    onBanner: () -> Unit,
    onCopyLightning: () -> Unit,
    block: ProfileBlockRowState? = null,
    onBlock: () -> Unit = {},
    onTeamReport: (() -> Unit)? = null,
    memberMute: ProfileMemberMuteRowState? = null,
    onMemberMute: () -> Unit = {},
    notificationSummary: String? = null,
    onNotifications: () -> Unit = {},
    sharedAvatars: @Composable () -> Unit = {},
    error: @Composable () -> Unit = {},
    adminActions: @Composable () -> Unit = {},
    startingAs: StartingAccount? = null,
    onStartGroupMeasured: ((androidx.compose.ui.geometry.Rect?, SettingsContour?) -> Unit)? = null,
) {
    SettingsScaffold(
        topBarActions = { StartingAccountIndicator(startingAs) },
        title = stringResource(R.string.person_profile_title),
        onBack = onBack,
        bottomBar = {
            if (person.hasTarget && !person.self) {
                PersonProfileBottomAction(
                    stringResource(R.string.message),
                    onMessage,
                    !busy,
                    busy,
                    modifier = Modifier.testTag(PROFILE_MESSAGE_ACTION_TAG),
                )
            }
        },
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier
                    .widthIn(max = 520.dp)
                    .fillMaxSize()
                    .whiteNoiseVerticalScroll(scroll)
                    .padding(vertical = WhiteNoiseSpacing.Section)
                    .testTag(PROFILE_SHEET_CONTENT_TAG),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                PersonProfileIdentity(person, copied, onCopy, onAvatar, onBanner, onCopyLightning)
                error()
                if (!person.hasTarget) {
                    Text(
                        stringResource(R.string.couldnt_read_profile_code),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (person.hasTarget && !person.self) {
                    if (fromGroup) {
                        SettingsSection(stringResource(R.string.profile_actions))
                    } else {
                        Spacer(Modifier.height(WhiteNoiseSpacing.Section))
                    }
                    SettingsGroup {
                        row("start_group") { row ->
                            val launch =
                                rememberMeasuredContourClick { origin, contour ->
                                    onStartGroupMeasured?.invoke(origin, contour) ?: onStartGroup()
                                }
                            SettingsAction(
                                row,
                                stringResource(R.string.person_start_group),
                                launch.second,
                                opensRoute = true,
                                enabled = !busy,
                                leading = { SettingsLeadingIcon(R.drawable.ic_group_add) },
                                modifier = launch.first.testTag("person_profile.start_group"),
                            )
                        }
                        row("add_to_group") { row ->
                            SettingsAction(
                                row,
                                stringResource(R.string.person_add_to_group),
                                onAddToGroup,
                                routeKey = ProfileSheetPage.ADD_TO_GROUPS,
                                opensRoute = true,
                                enabled = !busy,
                                leading = { SettingsLeadingIcon(R.drawable.ic_group_add) },
                                modifier = Modifier.testTag("person_profile.add_to_group"),
                            )
                        }
                        if (showSharedGroups) {
                            row("groups") { row ->
                                SettingsLink(
                                    row,
                                    stringResource(R.string.person_groups_in_common),
                                    onGroupEntry,
                                    routeKey = ProfileSheetPage.GROUPS_IN_COMMON,
                                    enabled = !busy,
                                    leading = sharedAvatars,
                                    modifier = Modifier.testTag("person_profile.groups"),
                                )
                            }
                        }
                        if (notificationSummary != null) {
                            row("notifications") { row ->
                                SettingsLink(
                                    row,
                                    stringResource(R.string.notifications),
                                    onNotifications,
                                    routeKey = ProfileSheetPage.NOTIFICATIONS,
                                    value = notificationSummary,
                                    enabled = !busy,
                                    leading = { SettingsLeadingIcon(R.drawable.ic_settings_notifications) },
                                    modifier = Modifier.testTag("person_profile.notifications"),
                                )
                            }
                        }
                        row("private") { row ->
                            SettingsAction(
                                row,
                                stringResource(R.string.profile_nickname_and_notes),
                                onPrivateDetails,
                                opensRoute = true,
                                enabled = !busy,
                                leading = { SettingsLeadingIcon(R.drawable.ic_edit) },
                                modifier = Modifier.testTag("person_profile.private_details"),
                            )
                        }
                        if (canPromote) {
                            row("promote") { row ->
                                SettingsAction(
                                    row,
                                    stringResource(R.string.person_promote_groups),
                                    onPromote,
                                    routeKey = ProfileSheetPage.MAKE_ADMIN,
                                    opensRoute = true,
                                    enabled = !busy,
                                    leading = { SettingsLeadingIcon(R.drawable.ic_admin_panel_settings) },
                                    modifier = Modifier.testTag("person_profile.promote_groups"),
                                )
                            }
                        }
                        row("follow") { row ->
                            SettingsAction(
                                row,
                                stringResource(
                                    if (follow.showsUnfollow) R.string.profile_unfollow else R.string.profile_follow,
                                ),
                                onFollow,
                                enabled = follow.enabled,
                                leading = {
                                    if (follow.inProgress) {
                                        CircularProgressIndicator(Modifier.size(24.dp))
                                    } else {
                                        SettingsLeadingIcon(
                                            if (follow.showsUnfollow) {
                                                R.drawable.ic_person_remove
                                            } else {
                                                R.drawable.ic_settings_person_add
                                            },
                                        )
                                    }
                                },
                                modifier = Modifier.testTag(PROFILE_FOLLOW_ACTION_TAG),
                            )
                        }
                        if (memberMute != null) {
                            row("member_mute") { row ->
                                SettingsAction(
                                    row,
                                    stringResource(memberMuteActionLabel(memberMute)),
                                    onMemberMute,
                                    enabled = memberMute.enabled,
                                    leading = { SettingsLeadingIcon(R.drawable.ic_notifications_off) },
                                    modifier = Modifier.testTag(PROFILE_MEMBER_MUTE_ACTION_TAG),
                                )
                            }
                        }
                        if (block != null) {
                            row("block") { row ->
                                SettingsAction(
                                    row,
                                    stringResource(blockActionLabel(block)),
                                    onBlock,
                                    enabled = block.enabled,
                                    destructive = !block.blocked,
                                    leading = {
                                        if (block.inProgress) {
                                            CircularProgressIndicator(Modifier.size(24.dp))
                                        } else {
                                            SettingsLeadingIcon(R.drawable.ic_block)
                                        }
                                    },
                                    modifier = Modifier.testTag(PROFILE_BLOCK_ACTION_TAG),
                                )
                            }
                        }
                        if (onTeamReport != null) {
                            row("team_report") { row ->
                                SettingsAction(
                                    row,
                                    stringResource(R.string.report_team_action),
                                    onTeamReport,
                                    leading = { SettingsLeadingIcon(R.drawable.ic_emoji_flags) },
                                    modifier = Modifier.testTag(PROFILE_TEAM_REPORT_ACTION_TAG),
                                )
                            }
                        }
                    }
                    adminActions()
                }
            }
        }
    }
}

/** The shared identity header, with the optional banner above the avatar and the about card and addresses below. */
@Suppress("FunctionNaming", "LongMethod")
@Composable
private fun PersonProfileIdentity(
    person: PersonProfilePresentation,
    copied: Boolean,
    onCopy: () -> Unit,
    onAvatar: () -> Unit,
    onBanner: () -> Unit,
    onCopyLightning: () -> Unit,
) {
    IdentityHeader(
        top = { contentWidth ->
            person.bannerUrl?.let { url ->
                // The banner fills the header's content width, so its bounded decode is derived from it (#2762).
                val banner = rememberProfileBannerLoadState(url, profileBannerTargetWidthPx(contentWidth))
                if (banner.visible) {
                    Surface(
                        onClick = onBanner,
                        enabled = banner.image != null,
                        shape = MaterialTheme.shapes.large,
                        modifier = Modifier.fillMaxWidth().aspectRatio(2f).testTag(PROFILE_BANNER_TAG),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            banner.image?.let {
                                Image(
                                    it,
                                    stringResource(R.string.profile_banner),
                                    Modifier.fillMaxSize(),
                                    contentScale = ContentScale.Crop,
                                )
                            }
                                ?: CircularProgressIndicator(Modifier.testTag(PROFILE_BANNER_LOADING_TAG))
                        }
                    }
                }
            }
        },
        avatar = { avatarSize ->
            val avatarPress = remember { MutableInteractionSource() }
            Box(
                Modifier.size(avatarSize).testTag("person_profile.avatar").shapedTouchTarget(
                    avatarPress,
                    enabled = person.avatarClickable,
                    onClickLabel = stringResource(R.string.profile_view_picture),
                    onClick = onAvatar,
                ),
            ) {
                Avatar(
                    person.title,
                    person.seed,
                    avatarSize,
                    pictureUrl = person.pictureUrl,
                    pictureDomain = AvatarImageLoader.publicProfiles(),
                    followedAccount = person.seed.takeUnless { person.self },
                )
                // The highlight covers the round avatar only — a clip on the box would cut away the followed
                // badge that overhangs the avatar's corner.
                Box(Modifier.matchParentSize().shapedPressFeedback(avatarPress, CircleShape))
            }
        },
    ) {
        val keyShown = person.publicKey.isNotBlank()
        val ready = !person.self && LocalReadyPeople.current.contains(person.seed)
        PersonProfileNames(person, keyShown, ready)
        person.about?.let { about ->
            Surface(
                Modifier.fillMaxWidth().testTag("person_profile.about"),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                EmojiLabel(
                    about,
                    Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.FormField),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyLarge.copy(fontStyle = FontStyle.Italic),
                    textAlign = TextAlign.Center,
                )
            }
        }
        person.nip05?.let { address ->
            Row(
                horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related / 2),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    address,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
                if (person.nip05Verified) {
                    Icon(
                        painterResource(R.drawable.ic_verified_filled),
                        stringResource(R.string.profile_nip05_verified),
                        Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        person.lightningAddress?.let { address ->
            Text(
                stringResource(R.string.person_lightning_display, address),
                Modifier
                    .clickable(
                        role = Role.Button,
                        onClickLabel = stringResource(R.string.copy),
                        onClick = onCopyLightning,
                    ).testTag("person_profile.lightning"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        if (keyShown) {
            // One key: short until tapped, then copied and expanded in full (#3321, #3565).
            CopyablePublicKey(
                npub = person.publicKey,
                copied = copied,
                onCopy = onCopy,
                targetTestTag = "person_profile.copy_public_key",
                textTestTag = "person_profile.full_public_key",
                readyToChat = ready && person.titleIsPublicKey,
            )
        }
    }
}

/**
 * The person's title and, when it differs, their published name. A nameless person is named by the complete key
 * block instead of a second shortened copy, and keeps an accessible heading (#3565).
 */
@Suppress("FunctionNaming")
@Composable
private fun PersonProfileNames(
    person: PersonProfilePresentation,
    keyShown: Boolean,
    ready: Boolean,
) {
    if (person.titleIsPublicKey && keyShown) {
        val heading = stringResource(R.string.profile)
        // Nonzero width keeps the heading's bounds visible to TalkBack's heading navigation.
        Spacer(
            Modifier
                .fillMaxWidth()
                .height(WhiteNoiseSpacing.FormField)
                .testTag("person_profile.key_heading")
                .semantics {
                    heading()
                    contentDescription = heading
                },
        )
    } else {
        NameWithReadyToChat(
            ready,
            MaterialTheme.typography.headlineSmall,
            Modifier.testTag("person_profile.name"),
            centered = true,
        ) {
            IdentityName(person.title, it, maxLines = Int.MAX_VALUE)
        }
    }
    if (person.title != person.publishedName && !(person.publishedNameIsPublicKey && keyShown)) {
        EmojiLabel(
            person.publishedName,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
    OfficialAccountTrustStatus(
        accountIdHexOrNpub = person.seed.takeIf { it.isNotBlank() } ?: person.publicKey,
        displayName = person.publishedName.takeUnless { person.publishedNameIsPublicKey },
        nip05 = person.nip05,
        allowImpersonationWarning = !person.self && person.hasTarget,
    )
}

/** Pinned Message/Add action uses the prototype's scroll-reactive low/container surface and bounded shared button. */
@Suppress("FunctionNaming")
@Composable
internal fun PersonProfileBottomAction(
    label: String,
    onClick: () -> Unit,
    enabled: Boolean,
    busy: Boolean = false,
    modifier: Modifier = Modifier,
    groupAction: Boolean = false,
) {
    val headerScrollState = LocalWhiteNoiseHeaderScroll.current?.state
    val scrolled by remember(headerScrollState) {
        derivedStateOf { (headerScrollState?.overlappedFraction ?: 0f) > 0f }
    }
    val color =
        animateColorAsState(
            if (scrolled) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surfaceContainerLow,
            label = "PersonProfileBottomAction",
        )
    val (originModifier, routeClick) =
        dev.ipf.whitenoise.android.ui.settings
            .rememberSettingsRouteClick(onClick)
    SettingsBottomAction(modifier.drawBehind { drawRect(color.value) }, Color.Transparent, elevated = false) {
        WhiteNoiseButton(
            routeClick,
            Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .align(Alignment.CenterHorizontally)
                .then(originModifier),
            enabled = enabled,
        ) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                Icon(
                    painterResource(
                        if (groupAction) {
                            R.drawable.ic_group_add
                        } else {
                            R.drawable.ic_settings_chat_bubble_outline
                        },
                    ),
                    null,
                    Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.width(WhiteNoiseSpacing.Related))
            Text(label)
        }
    }
}

/** Unblock reads as the inverse of the confirmed state, never of a request still in flight. */
private fun blockActionLabel(block: ProfileBlockRowState): Int {
    val label = if (block.blocked) R.string.profile_unblock else R.string.profile_block
    return label
}

/** Unmute reads as the inverse of the stored preference, so a success flips the row's own copy. */
private fun memberMuteActionLabel(memberMute: ProfileMemberMuteRowState): Int {
    val label = if (memberMute.muted) R.string.profile_unmute_in_group else R.string.profile_mute_in_group
    return label
}
