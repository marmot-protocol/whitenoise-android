@file:Suppress("MatchingDeclarationName") // The screen owns its small presentation state declaration.

package dev.ipf.whitenoise.android.ui.profile

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.Nip05Address
import dev.ipf.whitenoise.android.ui.common.AnimatedProfileAvatarOverlay
import dev.ipf.whitenoise.android.ui.common.IdentityHeader
import dev.ipf.whitenoise.android.ui.common.IdentityMonogram
import dev.ipf.whitenoise.android.ui.common.RandomProfileNameButton
import dev.ipf.whitenoise.android.ui.common.SurfaceMotion
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDropdownMenu
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseMenuItem
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.common.formViewport
import dev.ipf.whitenoise.android.ui.common.rememberFocusedFieldScroll
import dev.ipf.whitenoise.android.ui.common.rememberRecoverableAvatar
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.shapedPressFeedback
import dev.ipf.whitenoise.android.ui.common.trackedField
import dev.ipf.whitenoise.android.ui.common.whiteNoiseVerticalScroll
import dev.ipf.whitenoise.android.ui.settings.SettingsBottomAction
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

/** Native text states stay with the account-scoped owner across read/edit presentation changes. */
@Stable
internal class ProfileEditFields(
    initial: ProfileEditDraft,
) {
    val name = TextFieldState(initial.displayName)
    val address = TextFieldState(initial.nip05)
    val lightning = TextFieldState(initial.lud16)
    val about = TextFieldState(initial.about)

    /** Use the original field for editing. Read mode exposes only the domain of a root address. */
    @Composable
    fun displayAddress(editing: Boolean): TextFieldState {
        if (editing) return address
        val raw = address.text.toString()
        val shown = Nip05Address.forDisplay(raw)
        return if (shown == raw) address else remember(shown) { TextFieldState(shown) }
    }

    /** Applies an explicit load, cancellation or accepted-save baseline; typing never passes through this method. */
    fun restore(draft: ProfileEditDraft) {
        if (name.text.toString() != draft.displayName) name.setTextAndPlaceCursorAtEnd(draft.displayName)
        if (address.text.toString() != draft.nip05) address.setTextAndPlaceCursorAtEnd(draft.nip05)
        if (lightning.text.toString() != draft.lud16) lightning.setTextAndPlaceCursorAtEnd(draft.lud16)
        if (about.text.toString() != draft.about) about.setTextAndPlaceCursorAtEnd(draft.about)
    }
}

/** Profile form uses the prototype's read-first layout; application state owns publication, validation and images. */
@Suppress("FunctionNaming", "LongMethod", "LongParameterList", "CyclomaticComplexMethod")
@Composable
internal fun ProfileEditContent(
    fields: ProfileEditFields,
    readiness: ProfileReadiness = ProfileReadiness.Loading,
    seed: String,
    hasAccount: Boolean,
    editing: Boolean,
    ready: Boolean,
    imageActionsReady: Boolean = ready,
    openPictureActionsOnEntry: Boolean = false,
    busy: Boolean,
    pictureUrl: String?,
    bannerUrl: String?,
    pictureUploading: Boolean,
    bannerUploading: Boolean,
    picturePresent: Boolean,
    bannerPresent: Boolean,
    pictureValid: Boolean,
    bannerValid: Boolean,
    addressVerified: Boolean,
    addressValid: Boolean,
    lightningValid: Boolean,
    lightningChecking: Boolean,
    lightningError: Int?,
    saveEnabled: Boolean,
    saveFailed: Boolean,
    lightningFocusRequester: FocusRequester,
    onBack: () -> Unit,
    onEdit: () -> Unit,
    onSave: () -> Unit,
    onSuggestName: () -> Unit,
    onRestoreName: () -> Unit,
    nameDiffersFromSaved: Boolean,
    onOpenPicture: () -> Unit,
    onEditPicture: () -> Unit,
    onEditBanner: () -> Unit,
    onOpenBanner: () -> Unit,
    onPickImage: (ProfileImageTarget, Uri) -> Unit,
    onRemoveImage: (ProfileImageTarget) -> Unit,
    onPictureActionsOpened: () -> Unit = {},
) {
    SettingsScaffold(
        title = stringResource(R.string.profile),
        onBack = onBack,
        topBarActions = {
            if (!editing && hasAccount) {
                TextButton(onClick = onEdit, enabled = ready && !busy, modifier = Modifier.testTag("profile.edit")) {
                    Text(stringResource(R.string.edit))
                }
            }
        },
        bottomBar = {
            if (editing && hasAccount) {
                SettingsBottomAction(elevated = false) {
                    ProfileSaveButton(
                        enabled = saveEnabled,
                        busy = busy,
                        onSave = onSave,
                        busyLabel =
                            stringResource(
                                if (lightningChecking) R.string.profile_lightning_checking else R.string.profile_saving,
                            ),
                        modifier = Modifier.testTag("profile.save"),
                    )
                }
            }
        },
    ) {
        val form = rememberFocusedFieldScroll()
        Column(
            Modifier
                .fillMaxSize()
                .formViewport(form)
                .whiteNoiseVerticalScroll(form.state, fadeEnabled = false)
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin, vertical = WhiteNoiseSpacing.Section)
                .testTag("profile.form"),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
        ) {
            if (!hasAccount) {
                Text(stringResource(R.string.no_active_account_period))
                return@Column
            }
            IdentityHeader(
                // Reveal a late banner above the avatar while moving the form by the same measured distance.
                modifier =
                    if (!editing && rememberSystemAnimationsEnabled()) {
                        Modifier.animateContentSize(SurfaceMotion.Open.spec(), alignment = Alignment.BottomCenter)
                    } else {
                        Modifier
                    },
                outerInset = WhiteNoiseSpacing.CompactScreenMargin,
                top = {
                    if (bannerUrl != null) {
                        ProfileBanner(bannerUrl, onOpen = onOpenBanner, enabled = ready && !busy, owner = seed)
                    }
                    if (editing) {
                        ProfileImageActions(
                            seed,
                            ProfileImageTarget.Banner,
                            bannerPresent,
                            imageActionsReady && !busy && !bannerUploading,
                            bannerUploading,
                            onPickImage,
                            onEditBanner,
                            onRemoveImage,
                        )
                        if (!bannerValid) ProfileEditError(R.string.profile_banner_invalid)
                    }
                },
                avatar = { avatarSize ->
                    val avatarPress = remember { MutableInteractionSource() }
                    Box(
                        Modifier
                            .size(avatarSize)
                            .then(
                                if (pictureUrl != null) {
                                    Modifier.clickable(
                                        interactionSource = avatarPress,
                                        indication = null,
                                        role = Role.Button,
                                        onClick = onOpenPicture,
                                    )
                                } else {
                                    Modifier
                                },
                            ).testTag("profile.avatar"),
                    ) {
                        if (ready) {
                            ProfileAvatar(fields.name.text.toString(), seed, pictureUrl)
                        } else {
                            CircularProgressIndicator(
                                Modifier.align(Alignment.Center).testTag(PROFILE_HERO_LOADING_TAG),
                            )
                        }
                        // The highlight is drawn over the round avatar, which clips itself, so nothing is clipped
                        // twice.
                        Box(Modifier.matchParentSize().shapedPressFeedback(avatarPress, CircleShape))
                    }
                },
            ) {
                if (editing) {
                    ProfileImageActions(
                        seed,
                        ProfileImageTarget.Picture,
                        picturePresent,
                        imageActionsReady && !busy && !pictureUploading,
                        pictureUploading,
                        onPickImage,
                        onEditPicture,
                        onRemoveImage,
                        expandOnEntry = openPictureActionsOnEntry,
                        onEntryExpanded = onPictureActionsOpened,
                    )
                    if (!pictureValid) ProfileEditError(R.string.profile_picture_invalid)
                }
            }
            if (editing) {
                WhiteNoiseCallout(
                    title = stringResource(R.string.profile_is_public),
                    text = stringResource(R.string.profile_public_description),
                )
                ProfileReadinessChecklist(readiness)
            }
            WhiteNoiseTextField(
                state = fields.name,
                emojiAction = true,
                modifier = Modifier.trackedField(form).testTag("profile.name_field"),
                enabled = !busy,
                readOnly = !editing,
                label = { Text(stringResource(R.string.name)) },
                trailingIcon =
                    if (editing) {
                        {
                            RandomProfileNameButton(
                                enabled = !busy,
                                onClick = onSuggestName,
                                modifier = Modifier.testTag("profile.suggest_name"),
                            )
                        }
                    } else {
                        null
                    },
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions =
                    KeyboardOptions(
                        capitalization = KeyboardCapitalization.Words,
                        imeAction = ImeAction.Next,
                    ),
            )
            if (editing) {
                // Restoring the saved name remains separate from the dice action inside the field.
                TextButton(
                    onClick = onRestoreName,
                    enabled = !busy && nameDiffersFromSaved,
                    modifier = Modifier.testTag("profile.restore_name"),
                ) {
                    Text(stringResource(R.string.profile_restore_saved_name))
                }
            }
            WhiteNoiseTextField(
                state = fields.displayAddress(editing),
                modifier = Modifier.trackedField(form).testTag("profile.address_field"),
                enabled = !busy,
                readOnly = !editing,
                label = { Text(stringResource(R.string.nip_05)) },
                trailingIcon =
                    if (addressVerified) {
                        (
                            {
                                Icon(
                                    painterResource(R.drawable.ic_verified_filled),
                                    stringResource(R.string.profile_nip05_verified),
                                    tint = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        )
                    } else {
                        null
                    },
                errorMessage = if (addressValid) null else stringResource(R.string.profile_nip05_invalid),
                supportingText = {
                    val hint = if (addressValid) R.string.profile_nip05_hint else R.string.profile_nip05_invalid
                    Text(stringResource(hint))
                },
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions =
                    KeyboardOptions(
                        keyboardType = KeyboardType.Email,
                        imeAction = ImeAction.Next,
                        autoCorrectEnabled = false,
                    ),
            )
            val lightningMessage =
                when {
                    !lightningValid -> R.string.profile_lightning_invalid
                    lightningChecking -> R.string.profile_lightning_checking
                    lightningError != null -> lightningError
                    else -> R.string.profile_lightning_hint
                }
            WhiteNoiseTextField(
                state = fields.lightning,
                modifier =
                    Modifier
                        .trackedField(form)
                        .focusRequester(lightningFocusRequester)
                        .testTag("profile.lightning_field"),
                enabled = !busy,
                readOnly = !editing,
                label = { Text(stringResource(R.string.profile_lightning_address)) },
                errorMessage =
                    if (!lightningValid || lightningError != null) {
                        stringResource(lightningMessage)
                    } else {
                        null
                    },
                supportingText = { Text(stringResource(lightningMessage)) },
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions =
                    KeyboardOptions(
                        keyboardType = KeyboardType.Email,
                        imeAction = ImeAction.Next,
                        autoCorrectEnabled = false,
                    ),
            )
            WhiteNoiseTextField(
                state = fields.about,
                emojiAction = true,
                modifier = Modifier.trackedField(form).testTag("profile.about_field"),
                enabled = !busy,
                readOnly = !editing,
                label = { Text(stringResource(R.string.about)) },
                lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 3, maxHeightInLines = 6),
            )
            if (saveFailed) ProfileEditError(R.string.profile_publish_failed)
        }
    }
}

/** Inline failures for the profile images and publication. */
@Suppress("FunctionNaming")
@Composable
private fun ProfileEditError(
    @StringRes message: Int,
) {
    Text(stringResource(message), color = MaterialTheme.colorScheme.error)
}

/**
 * Prototype monogram/image geometry with production identity-scoped cache and reconnect recovery; a GIF
 * picture animates over its first frame under the shared profile-avatar policy.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ProfileAvatar(
    name: String,
    owner: String,
    url: String?,
) {
    val lifetime = AvatarImageLoader.currentCacheLifetime()
    val bitmap by key(owner, url, lifetime) {
        rememberRecoverableAvatar(
            initialImage = AvatarImageLoader.peek(url),
            enabled = url != null,
            awaitCached = { AvatarImageLoader.awaitCached(checkNotNull(url), lifetime) },
        ) {
            AvatarImageLoader.load(checkNotNull(url), AvatarImageLoader.publicProfiles(), owner)
        }
    }
    Box(
        Modifier.fillMaxSize().clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        val image = bitmap
        if (image != null) {
            Image(
                image,
                stringResource(R.string.profile_view_picture),
                Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
            AnimatedProfileAvatarOverlay(url, image, Modifier.fillMaxSize())
        } else {
            IdentityMonogram(name, style = MaterialTheme.typography.headlineMedium, blank = "?")
        }
    }
}

/** Banner uses the prototype's 2:1 image crop and large rounded shape with cached pixels on first composition. */
@Suppress("FunctionNaming")
@Composable
internal fun ProfileBanner(
    url: String,
    owner: String? = null,
    onOpen: () -> Unit,
    enabled: Boolean,
) {
    // Same bounded banner decode as the other profile-settings banner surface,
    // so sharpness never depends on which one the tester reached (#2762).
    val targetWidthPx = profileBannerTargetWidthPx(LocalConfiguration.current.screenWidthDp.dp)
    var bitmap by
        remember(url, targetWidthPx, owner) { mutableStateOf(AvatarImageLoader.peekBanner(url, targetWidthPx)) }
    var loaded by remember(url, targetWidthPx, owner) { mutableStateOf(bitmap != null) }
    LaunchedEffect(url, targetWidthPx, owner) {
        // A kind-0 banner is published, so it decodes in the public profiles.
        if (bitmap == null) {
            bitmap = AvatarImageLoader.loadBanner(url, targetWidthPx, AvatarImageLoader.publicProfiles(), owner)
        }
        loaded = true
    }
    Surface(
        onClick = onOpen,
        enabled = enabled,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth().aspectRatio(2f).testTag("profile.banner"),
    ) {
        Box(contentAlignment = Alignment.Center) {
            val image = bitmap
            if (image != null) {
                Image(
                    image,
                    stringResource(R.string.profile_banner),
                    Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else if (!loaded) {
                CircularProgressIndicator()
            } else {
                Text(stringResource(R.string.profile_image_failed))
            }
        }
    }
}

/**
 * Device selections carry the account identity that opened them; stale activity results never start an upload.
 * A requested entry expansion is acknowledged only after the enabled menu actually opens.
 */
@Suppress("FunctionNaming", "LongMethod", "LongParameterList", "CyclomaticComplexMethod")
@Composable
internal fun ProfileImageActions(
    owner: String,
    target: ProfileImageTarget,
    hasImage: Boolean,
    enabled: Boolean,
    busy: Boolean,
    onPick: (ProfileImageTarget, Uri) -> Unit,
    onWeb: () -> Unit,
    onRemove: (ProfileImageTarget) -> Unit,
    expandOnEntry: Boolean = false,
    onEntryExpanded: () -> Unit = {},
) {
    var expanded by remember(owner) { mutableStateOf(false) }
    var entryExpansionConsumed by remember(owner, target) { mutableStateOf(false) }
    var pickerOwner by rememberSaveable(owner, target.name) { mutableStateOf<String?>(null) }
    var launchFailed by remember(owner) { mutableStateOf(false) }
    val photos =
        rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            val valid = pickerOwner == owner
            pickerOwner = null
            if (valid && uri != null) onPick(target, uri)
        }
    val files =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val valid = pickerOwner == owner
            pickerOwner = null
            if (valid && uri != null) onPick(target, uri)
        }
    val actionTag = if (target == ProfileImageTarget.Banner) "profile.banner_actions" else "profile.photo_actions"
    LaunchedEffect(expandOnEntry, enabled) {
        if (expandOnEntry && enabled && !entryExpansionConsumed) {
            expanded = true
            entryExpansionConsumed = true
            onEntryExpanded()
        }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box {
            FilledTonalButton(
                onClick = { expanded = true },
                enabled = enabled,
                border = amoledOutlineBorder(enabled),
                modifier = Modifier.testTag(actionTag),
            ) {
                Text(
                    stringResource(
                        when {
                            target == ProfileImageTarget.Banner && hasImage -> R.string.profile_change_banner
                            target == ProfileImageTarget.Banner -> R.string.profile_add_banner
                            hasImage -> R.string.change_photo
                            else -> R.string.add_photo
                        },
                    ),
                )
            }
            WhiteNoiseDropdownMenu(
                expanded,
                onDismissRequest = { expanded = false },
                items =
                    buildList {
                        add(
                            WhiteNoiseMenuItem(stringResource(R.string.choose_photos), onClick = {
                                pickerOwner = owner
                                launchFailed =
                                    runCatching {
                                        photos.launch(
                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                        )
                                    }.isFailure
                                if (launchFailed) pickerOwner = null
                            }, icon = R.drawable.ic_image),
                        )
                        add(
                            WhiteNoiseMenuItem(stringResource(R.string.choose_files), onClick = {
                                pickerOwner = owner
                                launchFailed = runCatching { files.launch(arrayOf("image/*")) }.isFailure
                                if (launchFailed) pickerOwner = null
                            }, icon = R.drawable.ic_description),
                        )
                        add(
                            WhiteNoiseMenuItem(
                                stringResource(R.string.find_web_image),
                                onClick = onWeb,
                                icon = R.drawable.ic_search,
                            ),
                        )
                        if (hasImage) {
                            add(
                                WhiteNoiseMenuItem(
                                    stringResource(
                                        if (target ==
                                            ProfileImageTarget.Banner
                                        ) {
                                            R.string.profile_remove_banner
                                        } else {
                                            R.string.remove_photo
                                        },
                                    ),
                                    onClick = { onRemove(target) },
                                    icon = R.drawable.ic_delete,
                                    destructive = true,
                                ),
                            )
                        }
                    },
            )
        }
        if (busy) Text(stringResource(R.string.media_uploading))
        if (launchFailed) {
            Text(
                stringResource(R.string.toast_couldnt_prepare_image),
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}
