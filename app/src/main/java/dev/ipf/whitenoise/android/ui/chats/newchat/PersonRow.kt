package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.AgentAccountBadge
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.FollowedPersonBadge
import dev.ipf.whitenoise.android.ui.common.GroupAvatarAnimation
import dev.ipf.whitenoise.android.ui.common.LocalReadyPeople
import dev.ipf.whitenoise.android.ui.common.NameWithReadyToChat
import dev.ipf.whitenoise.android.ui.common.OfficialVerifiedBadge
import dev.ipf.whitenoise.android.ui.common.PublicKeyCopyText
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseListItemDefaults
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseListItemDefaults.segmentedShapes
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSelectionCheckbox
import dev.ipf.whitenoise.android.ui.common.abbreviatesPublicKey
import dev.ipf.whitenoise.android.ui.common.isFollowedPerson
import dev.ipf.whitenoise.android.ui.common.isKnownAgentAccount
import dev.ipf.whitenoise.android.ui.settings.rememberSettingsNativeSurface
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing.CompactScreenMargin
import dev.ipf.whitenoise.android.ui.theme.amoledSurfaceBorder
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme

/**
 * The one person (or chat) row of every picker: a segmented list item with the picker avatar, a title, an optional
 * subtitle and a [trailing] slot for a selection indicator, checkbox or action. [index] and [count] place the row in
 * its group so neighbours connect; a lone row keeps the defaults. A row that already sits inside its own card passes
 * `segmented = false` and draws no surface of its own.
 *
 * [isFollowed] adds the followed-person avatar badge and exports the localized `You follow`
 * state once from the row; a row naming its person as [followedAccount] gets both while the
 * active account follows them. [selectionState] remains separate so multi-select pickers can expose
 * selected and followed at the same time without making the badge look like a selection control.
 * [readyAccount] adds the Ready to chat icon at the end of the title while MDK reports that account as a ready follow
 * of the active account; it keeps the row's height and stays separate from the followed badge and its state.
 * [avatarAnimationKey] lets a stored person picture in [avatarImage] animate under the profile policy.
 * [avatarDomain] is the worker domain that decodes [avatarUrl], single-use unless the caller names one: a person
 * row passes [dev.ipf.whitenoise.android.core.AvatarImageLoader.publicProfiles], a group row its presentation's.
 * [publicKey] is the person's complete canonical npub: when the subtitle, or with [publicKeyInTitle] the nameless
 * title, displays that key, its own text copies the whole value while the row keeps its action (#3565).
 * [wrapPublicKey] keeps both ends of a short key visible at large font sizes, in either title or subtitle.
 * [publicKeyCopyEnabled] defaults to [enabled]; a row that refuses selection can still offer its key for copying,
 * and then the key takes its own keyboard focus, since the disabled row cannot. A row without [onClick] is read-only.
 * [nativeDestination] registers the card as an outlined destination of the settings card morph.
 * [role] overrides the clickable row's role, such as [Role.RadioButton] for a single choice; by default the row is a
 * button, or a checkbox when it has a [selectionState].
 * [selectionIndicator] draws the shared selection checkbox at the row's start, before the avatar. It follows a
 * multi-select [selectionState] by default; a single choice that overrides [role] shows none, and a row whose
 * [modifier] already owns its toggle semantics passes the state here alone.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("FunctionNaming", "LongMethod", "LongParameterList", "CyclomaticComplexMethod")
internal fun PersonRow(
    title: String,
    subtitle: String?,
    avatarSeed: String,
    avatarUrl: String?,
    modifier: Modifier = Modifier,
    index: Int = 0,
    count: Int = 1,
    segmented: Boolean = true,
    avatarImage: ImageBitmap? = null,
    avatarAnimationKey: String? = null,
    isFollowed: Boolean = false,
    followedAccount: String? = null,
    readyAccount: String? = null,
    officialAccount: String? = null,
    agentAccount: String? = null,
    selectionState: Boolean? = null,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    publicKey: String? = null,
    publicKeyInTitle: Boolean = false,
    publicKeyCopyEnabled: Boolean = enabled,
    wrapPublicKey: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    titleMaxLines: Int = 1,
    groupAnimation: GroupAvatarAnimation? = null,
    secondaryContent: (@Composable () -> Unit)? = null,
    avatarDomain: MediaTrustDomain = MediaTrustDomain.Unique,
    allowRemoteAvatarFetch: Boolean = true,
    nativeDestination: String? = null,
    role: Role? = null,
    selectionIndicator: ToggleableState? = selectionState?.takeIf { role == null }?.let(::ToggleableState),
) {
    val followed = isFollowedPerson(isFollowed, followedAccount)
    val followedStateDescription = if (followed) stringResource(R.string.user_search_you_follow) else null
    // The key takes its own focus stop only when the row offers none, so a selectable row keeps one stop.
    val keyFocusable = publicKeyCopyEnabled && (onClick == null || !enabled)
    val clickRole = role ?: if (selectionState == null) Role.Button else Role.Checkbox
    val shapes = if (segmented) segmentedShapes(index, count) else WhiteNoiseListItemDefaults.shapes()
    val surface = if (segmented) MaterialTheme.colorScheme.surfaceContainerLowest else Color.Transparent
    val colors = ListItemDefaults.colors(containerColor = surface)
    val rowModifier =
        modifier
            .fillMaxWidth()
            .nativeOutlineDestination(nativeDestination, shapes.shape)
            .let { if (segmented) it.amoledSurfaceBorder(shapes.shape) else it }
            .recipientRelationshipSemantics(followedStateDescription, selectionState)
    val leading: @Composable () -> Unit = {
        PersonRowLeading(selectionIndicator, enabled, followed) {
            PersonRowAvatar(
                title = title,
                seed = avatarSeed,
                url = avatarUrl,
                image = avatarImage,
                animationKey = avatarAnimationKey,
                groupAnimation = groupAnimation,
                domain = avatarDomain,
                allowRemoteFetch = allowRemoteAvatarFetch,
            )
        }
    }
    val headline: @Composable () -> Unit = {
        PersonRowHeadline(
            title = title,
            readyAccount = readyAccount,
            officialAccount = officialAccount,
            agentAccount = agentAccount,
            publicKey = publicKey,
            publicKeyInTitle = publicKeyInTitle,
            titleMaxLines = if (wrapPublicKey && publicKeyInTitle) Int.MAX_VALUE else titleMaxLines,
            publicKeyCopyEnabled = publicKeyCopyEnabled,
            keyFocusable = keyFocusable,
        )
    }
    val supporting: (@Composable () -> Unit)? =
        if (subtitle == null && secondaryContent == null) {
            null
        } else {
            {
                Column(verticalArrangement = Arrangement.spacedBy(Dimens.spaceXxs)) {
                    if (subtitle != null) {
                        ContactRowSubtitle(
                            subtitle,
                            stateOnly = followedStateDescription != null && subtitle == followedStateDescription,
                            publicKey = publicKey?.takeUnless { publicKeyInTitle },
                            enabled = publicKeyCopyEnabled,
                            keyboardFocusable = keyFocusable,
                            wrapPublicKey = wrapPublicKey,
                        )
                    }
                    secondaryContent?.invoke()
                }
            }
        }
    Column(Modifier.fillMaxWidth().padding(horizontal = if (segmented) CompactScreenMargin else 0.dp)) {
        if (onClick == null) {
            Surface(shape = shapes.shape, color = surface) {
                ListItem(
                    headlineContent = headline,
                    supportingContent = supporting,
                    leadingContent = leading,
                    trailingContent = trailing,
                    colors = colors,
                    modifier = rowModifier,
                )
            }
        } else {
            ListItem(
                onClick = onClick,
                onLongClick = onLongClick,
                enabled = enabled,
                shapes = shapes,
                colors = colors,
                modifier = rowModifier.semantics { this.role = clickRole },
                leadingContent = leading,
                supportingContent = supporting,
                trailingContent = trailing,
                content = headline,
            )
        }
        // Connected rows are separated by the list gap, not a drawn line.
        if (segmented && index < count - 1) Spacer(Modifier.height(WhiteNoiseListItemDefaults.segmentedGap))
    }
}

/** Draws the row's avatar with its declared worker domain and remote-fetch policy. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun PersonRowAvatar(
    title: String,
    seed: String,
    url: String?,
    image: ImageBitmap?,
    animationKey: String?,
    groupAnimation: GroupAvatarAnimation?,
    domain: MediaTrustDomain,
    allowRemoteFetch: Boolean,
) {
    Avatar(
        title = title,
        seed = seed,
        size = WhiteNoiseSizes.AvatarPicker,
        pictureUrl = url?.takeIf { image == null },
        picture = image,
        animationKey = animationKey,
        groupAnimation = groupAnimation,
        pictureDomain = domain,
        allowRemoteFetch = allowRemoteFetch,
    )
}

/** Headline text with optional Ready-to-chat marker, official badge, and AI agent badge. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun PersonRowHeadline(
    title: String,
    readyAccount: String?,
    officialAccount: String?,
    agentAccount: String?,
    publicKey: String?,
    publicKeyInTitle: Boolean,
    titleMaxLines: Int,
    publicKeyCopyEnabled: Boolean,
    keyFocusable: Boolean,
) {
    val ready = LocalReadyPeople.current.contains(readyAccount)
    val official = OfficialAccounts.isOfficialAccount(officialAccount)
    val isAgent = isKnownAgentAccount(agentAccount)
    val titleStyle = MaterialTheme.typography.bodyLarge
    val nameSlot: @Composable (Modifier) -> Unit = { nameModifier ->
        NameWithReadyToChat(ready, titleStyle, modifier = nameModifier) { textModifier ->
            PersonRowTitleContent(
                title = title,
                official = official,
                titleStyle = titleStyle,
                publicKey = publicKey,
                publicKeyInTitle = publicKeyInTitle,
                titleMaxLines = titleMaxLines,
                publicKeyCopyEnabled = publicKeyCopyEnabled,
                keyFocusable = keyFocusable,
                modifier = textModifier,
            )
        }
    }
    if (!isAgent) {
        nameSlot(Modifier)
    } else {
        val compactBadge = LocalDensity.current.fontScale >= PERSON_ROW_COMPACT_BADGE_FONT_SCALE
        Row(
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            nameSlot(Modifier.weight(1f, fill = false))
            AgentAccountBadge(compact = compactBadge)
        }
    }
}

/** Renders the row's display name or copyable key alongside an optional compact official badge. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun PersonRowTitleContent(
    title: String,
    official: Boolean,
    titleStyle: TextStyle,
    publicKey: String?,
    publicKeyInTitle: Boolean,
    titleMaxLines: Int,
    publicKeyCopyEnabled: Boolean,
    keyFocusable: Boolean,
    modifier: Modifier = Modifier,
) {
    val textContent: @Composable (Modifier) -> Unit = { textModifier ->
        if (publicKey != null && publicKeyInTitle) {
            PublicKeyCopyText(
                title,
                publicKey,
                textModifier,
                style = titleStyle,
                maxLines = titleMaxLines,
                enabled = publicKeyCopyEnabled,
                keyboardFocusable = keyFocusable,
            )
        } else {
            EmojiLabel(
                title,
                textModifier,
                style = titleStyle,
                maxLines = titleMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    if (!official) {
        textContent(modifier)
        return
    }
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        textContent(Modifier.weight(1f, fill = false))
        OfficialVerifiedBadge(compact = true)
    }
}

private const val PERSON_ROW_COMPACT_BADGE_FONT_SCALE = 1.5f

/** The shared selection checkbox, when the row has one, then the [avatar] with its followed badge. */
@Suppress("FunctionNaming")
@Composable
private fun PersonRowLeading(
    selectionIndicator: ToggleableState?,
    enabled: Boolean,
    followed: Boolean,
    avatar: @Composable () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (selectionIndicator != null) {
            WhiteNoiseSelectionCheckbox(selectionIndicator, enabled = enabled)
            Spacer(Modifier.width(Dimens.spaceSm))
        }
        Box(Modifier.size(WhiteNoiseSizes.AvatarPicker)) {
            avatar()
            if (followed) FollowedPersonBadge(Modifier.align(Alignment.BottomEnd))
        }
    }
}

/** Where a person's public key is displayed, so that text (and only that text) copies the whole key. */
internal data class PersonKeyPlacement(
    val publicKey: String?,
    val inTitle: Boolean,
    val subtitle: String?,
)

/**
 * Decides whether [title] or [subtitle] is an abbreviation of [npub]. A key title replaces a repeated key subtitle;
 * a name that merely starts with `npub1` stays a name.
 */
internal fun personKeyPlacement(
    title: String,
    subtitle: String?,
    npub: String,
): PersonKeyPlacement {
    val inTitle = abbreviatesPublicKey(title, npub)
    val visibleSubtitle = subtitle?.takeUnless { inTitle && abbreviatesPublicKey(it, npub) }
    val keySubtitle = visibleSubtitle != null && abbreviatesPublicKey(visibleSubtitle, npub)
    return PersonKeyPlacement(
        publicKey = npub.takeIf { inTitle || keySubtitle },
        inTitle = inTitle,
        subtitle = visibleSubtitle,
    )
}

/**
 * Reports an outlined native destination for the card morph between New message, New group and Set up group,
 * or nothing when [destination] is null. The stroke follows the AMOLED surface outline.
 */
@Composable
internal fun Modifier.nativeOutlineDestination(
    destination: String?,
    shape: Shape,
): Modifier =
    if (destination == null) {
        this
    } else {
        then(
            rememberSettingsNativeSurface(
                destination = destination,
                shape = shape,
                strokeColor =
                    if (isAmoledSurfaceTheme()) MaterialTheme.colorScheme.outlineVariant else Color.Unspecified,
            ).first,
        )
    }

/**
 * The row's second line: a [stateOnly] subtitle is already announced by the row, a [publicKey] subtitle copies that
 * whole key on its own tap (and by keyboard when [keyboardFocusable]), and anything else is plain text.
 */
@Composable
@Suppress("FunctionNaming")
internal fun ContactRowSubtitle(
    subtitle: String,
    stateOnly: Boolean,
    publicKey: String?,
    enabled: Boolean,
    keyboardFocusable: Boolean = false,
    wrapPublicKey: Boolean = false,
) {
    val style = MaterialTheme.typography.bodyMedium
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    if (publicKey != null && !stateOnly) {
        PublicKeyCopyText(
            subtitle,
            publicKey,
            style = style,
            color = color,
            maxLines = if (wrapPublicKey) Int.MAX_VALUE else 1,
            enabled = enabled,
            keyboardFocusable = keyboardFocusable,
        )
    } else {
        Text(
            subtitle,
            style = style,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = if (stateOnly) Modifier.clearAndSetSemantics { } else Modifier,
        )
    }
}

/** Adds followed and selection state to rows that expose either relationship. */
internal fun Modifier.recipientRelationshipSemantics(
    followedStateDescription: String?,
    selectionState: Boolean?,
): Modifier {
    if (followedStateDescription == null && selectionState == null) return this
    return semantics(mergeDescendants = true) {
        followedStateDescription?.let { stateDescription = it }
        selectionState?.let { selected = it }
    }
}
