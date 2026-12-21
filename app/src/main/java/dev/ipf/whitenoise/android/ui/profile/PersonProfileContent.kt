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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.Nip05Address
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.WebLinkConfirmation
import dev.ipf.whitenoise.android.ui.account.StartingAccount
import dev.ipf.whitenoise.android.ui.account.StartingAccountIndicator
import dev.ipf.whitenoise.android.ui.common.AgentAccountBadge
import dev.ipf.whitenoise.android.ui.common.AppDivider
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.IdentityHeader
import dev.ipf.whitenoise.android.ui.common.IdentityName
import dev.ipf.whitenoise.android.ui.common.LocalReadyPeople
import dev.ipf.whitenoise.android.ui.common.LocalWhiteNoiseHeaderScroll
import dev.ipf.whitenoise.android.ui.common.NameWithReadyToChat
import dev.ipf.whitenoise.android.ui.common.OfficialAccountTrustStatus
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButtonDefaults
import dev.ipf.whitenoise.android.ui.common.isKnownAgentAccount
import dev.ipf.whitenoise.android.ui.common.shapedPressFeedback
import dev.ipf.whitenoise.android.ui.common.shapedTouchTarget
import dev.ipf.whitenoise.android.ui.common.whiteNoiseVerticalScroll
import dev.ipf.whitenoise.android.ui.openMarkdownLink
import dev.ipf.whitenoise.android.ui.settings.CopyablePublicKey
import dev.ipf.whitenoise.android.ui.settings.SettingsBottomAction
import dev.ipf.whitenoise.android.ui.settings.SettingsContour
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.theme.AmoledProfileActionContainerColor
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme
import java.net.URI

/**
 * Person Profile surface consuming real identity/relationship state and leaving every mutation to its owner.
 *
 * [fromGroup] marks a profile opened from inside a group: the group-scoped [adminActions] section (per-member
 * mute and admin moderation) appears first above the general Contact, Groups, and isolated Safety sections.
 */
@Suppress("FunctionNaming", "LongMethod", "LongParameterList", "CyclomaticComplexMethod")
@Composable
internal fun PersonProfileContent(
    person: PersonProfilePresentation,
    scroll: ScrollState,
    follow: ProfileFollowRowState,
    busy: Boolean,
    fromGroup: Boolean,
    canPromote: Boolean = false,
    showSharedGroups: Boolean = false,
    copied: Boolean,
    onBack: () -> Unit,
    onMessage: () -> Unit,
    onFollow: () -> Unit,
    onPrivateDetails: () -> Unit = {},
    onStartGroup: () -> Unit = {},
    onGroupEntry: () -> Unit = {},
    onAddToGroup: () -> Unit = onGroupEntry,
    onPromote: () -> Unit = {},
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
    sharedGroupCount: Int = 0,
    hasPrivateNotes: Boolean = false,
    onOpenContactSettings: () -> Unit = onPrivateDetails,
    onOpenGroupsHub: () -> Unit = onGroupEntry,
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
                    val hasGroupCard = fromGroup || memberMute != null
                    if (fromGroup) {
                        adminActions()
                    } else if (memberMute != null) {
                        SettingsGroup(modifier = Modifier.padding(top = WhiteNoiseSpacing.FormField)) {
                            profileMemberMuteRow(memberMute, onMemberMute)
                        }
                    }
                    PersonProfilePrimaryGroup(
                        follow = follow,
                        sharedGroupCount = sharedGroupCount,
                        busy = busy,
                        hasGroupCardAbove = hasGroupCard,
                        onFollow = onFollow,
                        onOpenContactSettings = onOpenContactSettings,
                        onOpenGroupsHub = onOpenGroupsHub,
                    )
                    PersonProfileSafetySection(block = block, onBlock = onBlock, onTeamReport = onTeamReport)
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
        top = { width ->
            person.bannerUrl?.let { url ->
                // The banner fills the header's content width, so its bounded decode is derived from it (#2762).
                val banner = rememberProfileBannerLoadState(url, profileBannerTargetWidthPx(width), owner = person.seed)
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
                border = amoledOutlineBorder(),
            ) {
                EmojiLabel(
                    about,
                    Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.FormField),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Content),
                    textAlign = TextAlign.Center,
                )
            }
        }
        person.nip05?.let { address ->
            PersonProfileNip05Row(address = address, verified = person.nip05Verified)
        }
        person.lightningAddress?.let { address ->
            PersonProfileLightningRow(address = address, onCopy = onCopyLightning)
        }
        person.website?.let { url ->
            PersonProfileWebsiteRow(url = url)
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

/** The declared NIP-05 address, with its verification check when the address resolved to this person. */
@Suppress("FunctionNaming")
@Composable
private fun PersonProfileNip05Row(
    address: String,
    verified: Boolean,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related / 2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            Nip05Address.forDisplay(address),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
        )
        if (verified) {
            Icon(
                painterResource(R.drawable.ic_verified_filled),
                stringResource(R.string.profile_nip05_verified),
                Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * The person's kind-0 website (#5813), already canonicalized to an openable http(s) destination
 * by the metadata sanitizer. The tap opens the shared external-link confirmation first, and the
 * confirmed open re-enters the link policy, so what opens is exactly what was validated.
 */
@Suppress("FunctionNaming")
@Composable
private fun PersonProfileWebsiteRow(url: String) {
    val context = LocalContext.current
    val host =
        remember(url) {
            runCatching { URI(url).host }.getOrNull()?.takeIf(String::isNotBlank) ?: url
        }
    var confirmWebsite by remember { mutableStateOf(false) }
    Row(
        modifier =
            Modifier
                .heightIn(min = 48.dp)
                .clickable(
                    role = Role.Button,
                    onClickLabel = stringResource(R.string.profile_website),
                    onClick = { confirmWebsite = true },
                ).padding(horizontal = WhiteNoiseSpacing.Related)
                .testTag("person_profile.website"),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            host,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
        )
        Icon(
            painterResource(R.drawable.ic_open_in_new),
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (confirmWebsite) {
        WebLinkConfirmation(
            url = url,
            onDismiss = { confirmWebsite = false },
            onConfirm = {
                confirmWebsite = false
                openMarkdownLink(context, url)
            },
        )
    }
}

@Suppress("FunctionNaming")
@Composable
private fun PersonProfileLightningRow(
    address: String,
    onCopy: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .heightIn(min = 48.dp)
                .clickable(
                    role = Role.Button,
                    onClickLabel = stringResource(R.string.copy),
                    onClick = onCopy,
                ).padding(horizontal = WhiteNoiseSpacing.Related)
                .testTag("person_profile.lightning"),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.person_lightning_display, address),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Icon(
            painterResource(R.drawable.ic_content_copy),
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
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
    if (!person.self && isKnownAgentAccount(person.seed)) {
        AgentAccountBadge()
    }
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
    val amoled = isAmoledSurfaceTheme()
    val buttonColors = personProfileBottomActionColors(busy = busy)
    Box(modifier) {
        SettingsBottomAction(Modifier.drawBehind { drawRect(color.value) }, Color.Transparent, elevated = false) {
            Button(
                onClick = routeClick,
                modifier =
                    Modifier
                        .widthIn(max = 520.dp)
                        .fillMaxWidth()
                        .heightIn(min = WhiteNoiseButtonDefaults.TaskHeight)
                        .align(Alignment.CenterHorizontally)
                        .then(originModifier),
                enabled = enabled,
                colors = buttonColors,
                border = null,
                contentPadding = WhiteNoiseButtonDefaults.TaskContentPadding,
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        Modifier.size(20.dp),
                        color = if (amoled) LocalContentColor.current else ProgressIndicatorDefaults.circularColor,
                        strokeWidth = 2.dp,
                    )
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
        // Keep the viewport height fixed when a returning profile restores its scroll offset.
        if (scrolled) AppDivider()
    }
}

private const val AMOLED_PROFILE_ACTION_DISABLED_CONTAINER_ALPHA = 0.6f
private const val AMOLED_PROFILE_ACTION_DISABLED_CONTENT_ALPHA = 0.38f

/**
 * Resolves colors for [PersonProfileBottomAction]. Light and Dark keep Material's default filled primary
 * button; AMOLED uses a dark neutral borderless fill so the action stays distinct from pure black without
 * glare, keeping label, icon, and busy progress indicator readable in white.
 */
@Composable
internal fun personProfileBottomActionColors(busy: Boolean) =
    if (isAmoledSurfaceTheme()) {
        ButtonDefaults.buttonColors(
            containerColor = AmoledProfileActionContainerColor,
            contentColor = MaterialTheme.colorScheme.onSurface,
            disabledContainerColor =
                if (busy) {
                    AmoledProfileActionContainerColor
                } else {
                    AmoledProfileActionContainerColor.copy(alpha = AMOLED_PROFILE_ACTION_DISABLED_CONTAINER_ALPHA)
                },
            disabledContentColor =
                MaterialTheme.colorScheme.onSurface.copy(
                    alpha = if (busy) 1f else AMOLED_PROFILE_ACTION_DISABLED_CONTENT_ALPHA,
                ),
        )
    } else {
        ButtonDefaults.buttonColors()
    }
