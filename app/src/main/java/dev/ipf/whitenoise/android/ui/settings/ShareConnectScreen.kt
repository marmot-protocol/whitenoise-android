package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.Nip05Address
import dev.ipf.whitenoise.android.core.ProfileLink
import dev.ipf.whitenoise.android.share.QrShareCardSpec
import dev.ipf.whitenoise.android.share.launchOutboundShare
import dev.ipf.whitenoise.android.share.outboundShareIntent
import dev.ipf.whitenoise.android.share.presentOutboundShareFailure
import dev.ipf.whitenoise.android.share.shareProfileCard
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.resolveNostrEntityAccountIdHex
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.AdaptiveContent
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.COPIED_FEEDBACK_MILLIS
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDropdownMenu
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseMenuItem
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCopier
import dev.ipf.whitenoise.android.ui.common.whiteNoiseVerticalScroll
import dev.ipf.whitenoise.android.ui.profile.ProfileQrGallerySave
import dev.ipf.whitenoise.android.ui.qr.LocalProfileQrPopupRotation
import dev.ipf.whitenoise.android.ui.qr.QrScanOutcome
import dev.ipf.whitenoise.android.ui.qr.QrScanResult
import dev.ipf.whitenoise.android.ui.qr.QrScanUseCase
import dev.ipf.whitenoise.android.ui.qr.QrScannerDialog
import dev.ipf.whitenoise.android.ui.qr.orientFlipToShowQr
import dev.ipf.whitenoise.android.ui.qr.rememberProfileQrScreenActive
import dev.ipf.whitenoise.android.ui.qr.warningToastRes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Sizes fixed by the prototype's Share & Connect layout. */
private object ShareConnectDefaults {
    const val AVATAR_WIDTH_FRACTION = 0.32f
    val AvatarMinSize = 104.dp
    val AvatarMaxSize = 152.dp
    val ErrorMaxWidth = 440.dp
    val IconSize = 24.dp
}

/**
 * Share & Connect for the active profile: identity, copyable public key, QR code and the scanner that opens a scanned
 * profile through the production profile presentation.
 */
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod") // One account-owned route and scanner receipt.
@Composable
internal fun ShareConnectScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    isCurrent: () -> Boolean = { true },
    onScannedProfile: ((QrScanOutcome) -> Unit)? = null,
    scannerContent: @Composable (() -> Unit, (String) -> Unit) -> Unit = { dismiss, scan ->
        QrScannerDialog(onDismiss = dismiss, onScan = scan)
    },
) {
    val account = appState.activeAccount ?: return
    val accountIdHex = account.accountIdHex
    val runtime = appState.runtimeGeneration
    var routeActive by rememberProfileQrScreenActive(accountIdHex, runtime)

    /** True while the screen still shows the active account and no teardown runs. */
    fun ownsScreen(): Boolean {
        val sameOwner = appState.activeAccountRef == account.label && appState.runtimeGeneration == runtime
        val blocked = appState.signOutInProgress || appState.wipeInProgress
        return routeActive && sameOwner && !blocked && isCurrent()
    }
    val npub = appState.npubForDisplay(accountIdHex)
    val profile =
        ShareConnectProfile(
            name = appState.displayName(accountIdHex),
            npub = npub,
            seed = accountIdHex,
            pictureUrl = appState.avatarUrl(accountIdHex),
            nostrAddress = appState.userProfileCached(accountIdHex)?.nip05.orEmpty(),
        )
    val link = remember(npub) { ProfileLink.parse(npub) }
    val context = LocalContext.current
    val clipboard = rememberClipboardCopier()
    val shareProfileTitle = stringResource(R.string.share_profile)
    var copied by rememberSaveable(accountIdHex) { mutableStateOf(false) }
    var scannerSession by remember(accountIdHex, runtime) { mutableStateOf<Long?>(null) }
    var nextScannerSession by remember(accountIdHex, runtime) { mutableStateOf(0L) }
    var scanRequestToken by remember(accountIdHex, runtime) { mutableStateOf(0L) }
    var scanInvalid by rememberSaveable(accountIdHex) { mutableStateOf(false) }
    var pictureShareInProgress by remember(accountIdHex, runtime) { mutableStateOf(false) }
    val gallerySave = remember(accountIdHex, runtime) { ProfileQrGallerySave() }
    val saveScope = rememberCoroutineScope()
    val profileCardHeadline = stringResource(R.string.profile_share_card_headline)

    LaunchedEffect(copied) {
        if (copied) {
            delay(COPIED_FEEDBACK_MILLIS)
            copied = false
        }
    }

    ShareConnectContent(
        profile = profile,
        qrContent = link?.qrUri ?: npub,
        copied = copied,
        scanInvalid = scanInvalid,
        pictureShareInProgress = pictureShareInProgress,
        gallerySaveInProgress = gallerySave.inProgress,
        canShareUrl = (link?.uri ?: npub).isNotBlank(),
        canSaveToGallery = link != null,
        onSaveToGallery = save@{
            val exportInProgress = pictureShareInProgress || gallerySave.inProgress
            if (!ownsScreen() || exportInProgress || link == null) return@save
            appState.noteNotificationMoment()
            val spec =
                QrShareCardSpec(
                    headline = profileCardHeadline,
                    qrPayload = link.qrUri,
                    displayName = profile.name,
                    avatar = AvatarImageLoader.peekBitmap(profile.pictureUrl),
                )
            saveScope.launch(start = CoroutineStart.UNDISPATCHED) {
                runCatchingCancellable { gallerySave.save(context, spec, ::ownsScreen) }
                    .onSuccess { saved ->
                        if (ownsScreen() && saved != null) {
                            if (saved) {
                                appState.presentTransient(R.string.media_saved)
                            } else {
                                appState.present(R.string.media_save_failed)
                            }
                        }
                    }.onFailure { if (ownsScreen()) appState.present(R.string.media_save_failed) }
            }
        },
        onBack = {
            if (ownsScreen()) {
                routeActive = false
                onBack()
            }
        },
        onShareUrl = { if (ownsScreen()) shareProfileUrl(context, appState, link, npub, shareProfileTitle) },
        onSharePicture = picture@{
            val exportInProgress = pictureShareInProgress || gallerySave.inProgress
            if (!ownsScreen() || exportInProgress || link == null) return@picture
            pictureShareInProgress = true
            appState.noteNotificationMoment()
            appState.launchMutation {
                runCatchingCancellable {
                    appState.shareProfileCard(
                        context = context,
                        accountRef = account.label,
                        spec =
                            QrShareCardSpec(
                                headline = profileCardHeadline,
                                qrPayload = link.qrUri,
                                displayName = profile.name,
                                avatar = AvatarImageLoader.peekBitmap(profile.pictureUrl),
                            ),
                        fallbackText = link.uri,
                        title = shareProfileTitle,
                        isCurrent = ::ownsScreen,
                    )
                }.onFailure {
                    if (ownsScreen()) appState.presentOutboundShareFailure("PROFILE_PICTURE_SHARE", it)
                }
                if (ownsScreen()) pictureShareInProgress = false
            }
        },
        onCopy = { if (ownsScreen() && npub.isNotBlank() && clipboard.copy(npub)) copied = true },
        onOpenScanner = {
            if (ownsScreen() && scannerSession == null) {
                scanInvalid = false
                scanRequestToken++
                nextScannerSession++
                scannerSession = nextScannerSession
            }
        },
    )

    ShareConnectScannerHost(
        scanSession = scannerSession,
        ownsScreen = ::ownsScreen,
        scannerContent = scannerContent,
        onDismiss = { if (ownsScreen() && scannerSession == it) scannerSession = null },
    ) { session, raw ->
        if (!ownsScreen() || scannerSession != session) return@ShareConnectScannerHost
        scannerSession = null
        val token = ++scanRequestToken
        val isLatest = { ownsScreen() && scanRequestToken == token }
        handleShareConnectScan(raw, appState, saveScope, isLatest, onScannedProfile) { scanInvalid = true }
    }
}

/** Shares the active profile URL only when a non-blank link or npub has settled in cache. */
private fun shareProfileUrl(
    context: android.content.Context,
    appState: WhiteNoiseAppState,
    link: ProfileLink?,
    npub: String,
    title: String,
) {
    val payload = (link?.uri ?: npub).takeIf(String::isNotBlank) ?: return
    appState.noteNotificationMoment()
    launchOutboundShare(context, outboundShareIntent(payload, emptyList()), title)
        .onFailure { appState.presentOutboundShareFailure("PROFILE_URL_SHARE", it) }
}

/** Hosts the active Share & Connect QR scanner while the screen owns the current session. */
@Composable
@Suppress("FunctionNaming")
private fun ShareConnectScannerHost(
    scanSession: Long?,
    ownsScreen: () -> Boolean,
    scannerContent: @Composable (() -> Unit, (String) -> Unit) -> Unit,
    onDismiss: (Long) -> Unit,
    onAccepted: (Long, String) -> Unit,
) {
    if (scanSession != null && ownsScreen()) {
        scannerContent({ onDismiss(scanSession) }) { raw -> onAccepted(scanSession, raw) }
    }
}

/** Resolves a scanned profile QR off-main and opens the profile only while [ownsScreen] still holds. */
@Suppress("LongParameterList") // Bundles scan inputs and screen-ownership callbacks for one async scan handoff.
private fun handleShareConnectScan(
    raw: String,
    appState: WhiteNoiseAppState,
    scope: kotlinx.coroutines.CoroutineScope,
    ownsScreen: () -> Boolean,
    onScannedProfile: ((QrScanOutcome) -> Unit)?,
    onInvalid: () -> Unit,
) {
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        val outcome =
            QrScanResult.resolveSuspend(raw, QrScanUseCase.ViewProfile, appState::resolveNostrEntityAccountIdHex)
        if (!ownsScreen()) return@launch
        when (outcome) {
            is QrScanOutcome.OpenProfileNpub ->
                if (onScannedProfile != null) onScannedProfile(outcome) else appState.presentProfile(outcome.npub)
            is QrScanOutcome.OpenProfileNprofile ->
                if (onScannedProfile != null) {
                    onScannedProfile(outcome)
                } else {
                    appState.presentNostrProfile(outcome.nprofile)
                }
            is QrScanOutcome.BlockedSensitivePayload -> appState.present(outcome.kind.warningToastRes())
            QrScanOutcome.Invalid, is QrScanOutcome.FillRecipientQuery -> onInvalid()
        }
    }
}

/** The active profile as Share & Connect presents it. */
internal data class ShareConnectProfile(
    val name: String,
    val npub: String,
    val seed: String,
    val pictureUrl: String?,
    val nostrAddress: String,
)

/** Share & Connect: the shared top bar with a share action, identity column and pinned scan button. */
@Suppress("FunctionNaming", "LongMethod", "LongParameterList") // Single visual surface with one anchored share menu.
@Composable
internal fun ShareConnectContent(
    profile: ShareConnectProfile,
    qrContent: String,
    copied: Boolean,
    scanInvalid: Boolean,
    pictureShareInProgress: Boolean = false,
    gallerySaveInProgress: Boolean = false,
    canShareUrl: Boolean = qrContent.isNotBlank(),
    canSaveToGallery: Boolean = qrContent.isNotBlank(),
    onSaveToGallery: () -> Unit = {},
    onBack: () -> Unit,
    onShareUrl: () -> Unit,
    onSharePicture: () -> Unit,
    onCopy: () -> Unit,
    onOpenScanner: () -> Unit,
) {
    WhiteNoiseScaffold(
        modifier = Modifier.fillMaxSize().testTag("share_connect.screen"),
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        topBar = {
            WhiteNoiseTopBar(
                title = stringResource(R.string.share_and_connect),
                onBack = onBack,
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                actions = {
                    ShareConnectShareAction(
                        pictureShareInProgress = pictureShareInProgress,
                        gallerySaveInProgress = gallerySaveInProgress,
                        canShareUrl = canShareUrl,
                        canSaveToGallery = canSaveToGallery,
                        onShareUrl = onShareUrl,
                        onSharePicture = onSharePicture,
                        onSaveToGallery = onSaveToGallery,
                    )
                },
            )
        },
        bottomBar = { ShareConnectBottomAction(scanInvalid = scanInvalid, onClick = onOpenScanner) },
    ) { innerPadding ->
        AdaptiveContent(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            ShareProfileContent(profile, qrContent, copied, onCopy)
        }
    }
}

/**
 * Top-bar Share action: the trigger and its anchored menu with Share profile URL, Share profile card and Save to
 * Gallery. Any export disables the trigger and every export entry, and a save announces Saving to TalkBack.
 */
@Suppress("FunctionNaming", "LongMethod", "LongParameterList") // One trigger, its busy semantics and its menu rows.
@Composable
private fun ShareConnectShareAction(
    pictureShareInProgress: Boolean,
    gallerySaveInProgress: Boolean,
    canShareUrl: Boolean,
    canSaveToGallery: Boolean,
    onShareUrl: () -> Unit,
    onSharePicture: () -> Unit,
    onSaveToGallery: () -> Unit,
) {
    val shareLabel = stringResource(R.string.share_profile)
    val savingLabel = stringResource(R.string.photo_editor_saving_action)
    val exporting = pictureShareInProgress || gallerySaveInProgress
    var menuExpanded by rememberShareConnectMenuExpanded(exporting)

    Box {
        SettingsSearchRowReveal("share_profile", modifier = Modifier) {
            IconButton(
                onClick = { menuExpanded = true },
                enabled = !exporting,
                modifier =
                    Modifier
                        .testTag("share_connect.share")
                        .explainOnLongPress(shareLabel, R.string.explanation_organize_share_menu)
                        .semantics {
                            if (exporting) contentDescription = shareLabel
                            if (gallerySaveInProgress) stateDescription = savingLabel
                        },
            ) {
                if (exporting) {
                    CircularProgressIndicator(Modifier.size(ShareConnectDefaults.IconSize), strokeWidth = 2.dp)
                } else {
                    Icon(painter = painterResource(R.drawable.ic_share), contentDescription = shareLabel)
                }
            }
        }
        WhiteNoiseDropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            modifier = Modifier.orientFlipToShowQr(LocalProfileQrPopupRotation.current),
            items =
                shareConnectMenuItems(
                    canShareUrl = canShareUrl && !exporting,
                    canExportCard = canSaveToGallery && !exporting,
                    onShareUrl = onShareUrl,
                    onSharePicture = onSharePicture,
                    onSaveToGallery = onSaveToGallery,
                ),
        )
    }
}

/** Builds the Share & Connect overflow items, disabling URL and card actions until the identity warms. */
@Composable
private fun shareConnectMenuItems(
    canShareUrl: Boolean,
    canExportCard: Boolean,
    onShareUrl: () -> Unit,
    onSharePicture: () -> Unit,
    onSaveToGallery: () -> Unit,
): List<WhiteNoiseMenuItem> {
    val urlLabel = stringResource(R.string.share_profile_url)
    val cardLabel = stringResource(R.string.share_profile_picture)
    val galleryLabel = stringResource(R.string.share_connect_save_to_gallery)
    return listOf(
        WhiteNoiseMenuItem(
            urlLabel,
            onShareUrl,
            R.drawable.ic_link,
            enabled = canShareUrl,
            modifier = Modifier.explainOnLongPress(urlLabel, R.string.explanation_organize_share_url),
        ),
        WhiteNoiseMenuItem(
            cardLabel,
            onSharePicture,
            R.drawable.ic_image,
            enabled = canExportCard,
            modifier = Modifier.explainOnLongPress(cardLabel, R.string.explanation_organize_share_card),
        ),
        WhiteNoiseMenuItem(
            galleryLabel,
            onSaveToGallery,
            R.drawable.ic_download,
            enabled = canExportCard,
            modifier =
                Modifier
                    .testTag("share_connect.save_to_gallery")
                    .explainOnLongPress(galleryLabel, R.string.explanation_organize_share_gallery),
        ),
    )
}

@Composable
private fun rememberShareConnectMenuExpanded(exporting: Boolean): MutableState<Boolean> {
    val expanded = remember { mutableStateOf(false) }
    LaunchedEffect(exporting) { if (exporting) expanded.value = false }
    return expanded
}

/** Avatar, name, address, copy capsule, QR card and caption, centered in a scrolling column. */
@Suppress("FunctionNaming", "LongMethod")
@Composable
private fun ShareProfileContent(
    profile: ShareConnectProfile,
    qrContent: String,
    copied: Boolean,
    onCopy: () -> Unit,
) {
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().whiteNoiseVerticalScroll(rememberScrollState()),
        contentAlignment = Alignment.TopCenter,
    ) {
        val avatarSize =
            (maxWidth * ShareConnectDefaults.AVATAR_WIDTH_FRACTION)
                .coerceIn(ShareConnectDefaults.AvatarMinSize, ShareConnectDefaults.AvatarMaxSize)
        val availableWidth = maxWidth
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(
                        start = WhiteNoiseSpacing.CompactScreenMargin,
                        end = WhiteNoiseSpacing.CompactScreenMargin,
                        top = WhiteNoiseSpacing.Section,
                        bottom = WhiteNoiseSpacing.Section,
                    ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Avatar(
                title = profile.name,
                seed = profile.seed,
                size = avatarSize,
                pictureUrl = profile.pictureUrl,
                pictureDomain = AvatarImageLoader.publicProfiles(),
            )
            EmojiLabel(
                text = profile.name,
                modifier = Modifier.padding(top = WhiteNoiseSpacing.FormField).testTag("share_connect.profile_name"),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            )
            if (profile.nostrAddress.isNotBlank()) {
                Text(
                    text = Nip05Address.forDisplay(profile.nostrAddress),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            SettingsSearchRowReveal("copy_public_key", modifier = Modifier.padding(top = 4.dp)) {
                // One key: short until tapped, then copied and expanded in full for comparison (#3321).
                CopyablePublicKey(
                    npub = profile.npub,
                    copied = copied,
                    onCopy = onCopy,
                    targetTestTag = "share_connect.copy_public_key",
                    textTestTag = "share_connect.full_public_key",
                )
            }
            IdentityQrCodeSurface(
                value = qrContent,
                availableWidth = availableWidth,
                contentDescription = stringResource(R.string.profile_qr_code),
                testTag = "share_connect.qr_surface",
                modifier = Modifier.padding(top = 16.dp),
            )
            Text(
                text = stringResource(R.string.scan_to_connect),
                modifier = Modifier.padding(top = 1.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyLarge,
            )
        }
    }
}

/** Keeps the scan result visible beside the next scan action when the scanner closes. */
@Suppress("FunctionNaming")
@Composable
private fun ShareConnectBottomAction(
    scanInvalid: Boolean,
    onClick: () -> Unit,
) {
    val scanLabel = stringResource(R.string.scan_qr_code)
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        AdaptiveContent {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(WhiteNoiseSpacing.PinnedActionInset),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
            ) {
                if (scanInvalid) {
                    WhiteNoiseCallout(
                        text = stringResource(R.string.error_not_white_noise_profile_qr),
                        modifier =
                            Modifier
                                .widthIn(max = ShareConnectDefaults.ErrorMaxWidth)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                        icon = R.drawable.ic_error,
                        isError = true,
                    )
                }
                SettingsSearchRowReveal("scan_qr_code", modifier = Modifier.fillMaxWidth()) {
                    WhiteNoiseButton(
                        onClick = onClick,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .testTag("share_connect.open_scanner")
                                .explainOnLongPress(scanLabel, R.string.explanation_organize_share_scan),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_qr_code_scanner),
                            contentDescription = null,
                            modifier = Modifier.size(ShareConnectDefaults.IconSize),
                        )
                        Spacer(Modifier.width(WhiteNoiseSpacing.Related))
                        Text(scanLabel)
                    }
                }
            }
        }
    }
}
