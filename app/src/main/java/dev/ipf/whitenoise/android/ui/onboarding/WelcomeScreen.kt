package dev.ipf.whitenoise.android.ui.onboarding

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.ScaffoldTopBarWithNoticeSlot
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.common.amoledSecondaryOutlineBorder
import dev.ipf.whitenoise.android.ui.common.amoledSecondaryOutlinedButtonColors
import dev.ipf.whitenoise.android.ui.common.nativePageBody
import dev.ipf.whitenoise.android.ui.common.whiteNoiseVerticalScroll
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.RemoteSignerEntry
import dev.ipf.whitenoise.android.ui.onboarding.setup.DirectoryDraft
import dev.ipf.whitenoise.android.ui.settings.SettingsNativeViewport
import dev.ipf.whitenoise.android.ui.settings.rememberSettingsNativeSurface
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

/**
 * Selects Welcome or Sign In using [signingInState], which a host can retain while showing another flow.
 * When [signInField] is provided, it owns the live text input so keystrokes stay scoped inside [SignInContent].
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun OnboardingContent(
    identity: String = "",
    creatingIdentity: Boolean,
    signingInBusy: Boolean,
    onIdentityChange: (String) -> Unit,
    onCreateIdentity: () -> Unit,
    onImportIdentity: (String) -> Unit,
    importErrorRes: Int? = null,
    onImportErrorChange: (Int?) -> Unit = {},
    offlineErrorVisible: Boolean = false,
    onOfflineRetry: () -> Unit = {},
    onOfflineErrorDismiss: () -> Unit = {},
    loggingInWithAmber: Boolean = false,
    amberSignInStage: Int? = null,
    amberSignerAvailable: Boolean = false,
    onLoginWithAmber: () -> Unit = {},
    recoveryConsentVisible: Boolean = false,
    onRecoveryConsentConfirm: () -> Unit = {},
    onRecoveryConsentDismiss: () -> Unit = {},
    savedAccounts: List<OnboardingSavedAccountUi> = emptyList(),
    reactivatingAccountLabel: String? = null,
    onContinueWithSavedAccount: (String) -> Unit = {},
    onRecoverSavedAccount: (String) -> Unit = {},
    signInField: SignInFieldState? = null,
    onUseRemoteSigner: ((RemoteSignerEntry) -> Unit)? = null,
    signingInState: MutableState<Boolean> = remember { mutableStateOf(signingInBusy || loggingInWithAmber) },
    onSignInCancelled: () -> Unit = {},
    directory: DirectoryDraft? = null,
    onOpenNetworkProxy: (() -> Unit)? = null,
    @StringRes networkProxyLabelRes: Int? = null,
) {
    val busy = creatingIdentity || signingInBusy || loggingInWithAmber || reactivatingAccountLabel != null
    val savedProfileNotice = OnboardingSavedProfileNotice(importErrorRes, onImportErrorChange)
    if (signingInState.value) {
        SignInContent(
            directory = directory,
            identity = identity,
            busy = busy,
            errorRes = importErrorRes,
            offlineErrorVisible = offlineErrorVisible,
            onOfflineRetry = onOfflineRetry,
            onIdentityChange = onIdentityChange,
            onErrorChange = onImportErrorChange,
            onBack = {
                onOfflineErrorDismiss()
                savedProfileNotice.clear()
                signingInState.value = false
                onSignInCancelled()
            },
            onSignIn = { onImportIdentity((signInField?.key?.text?.toString() ?: identity).trim()) },
            onSignInValue = { onImportIdentity(it.trim()) },
            recoveryConsentVisible = recoveryConsentVisible,
            onRecoveryConsentConfirm = onRecoveryConsentConfirm,
            onRecoveryConsentDismiss = onRecoveryConsentDismiss,
            signInField = signInField,
            amberSignerAvailable = amberSignerAvailable,
            loggingInWithAmber = loggingInWithAmber,
            amberSignInStage = amberSignInStage,
            onLoginWithAmber = savedProfileNotice.beforeAmber(onLoginWithAmber),
            onUseRemoteSigner = onUseRemoteSigner?.let(savedProfileNotice::beforeRemoteSigner),
            groupSignerOptions = true,
            topBarActions = {
                SignInProxyAction(busy, networkProxyLabelRes, onOpenNetworkProxy)
            },
        )
    } else {
        WelcomeScreen(
            directory = directory,
            busy = busy,
            creatingIdentity = creatingIdentity,
            onSignIn = {
                onOfflineErrorDismiss()
                signingInState.value = true
            },
            onSignUp = onCreateIdentity,
            savedAccounts = savedAccounts,
            reactivatingAccountLabel = reactivatingAccountLabel,
            onContinueWithSavedAccount = onContinueWithSavedAccount,
            onRecoverSavedAccount = onRecoverSavedAccount,
            offlineErrorVisible = offlineErrorVisible,
            onOfflineRetry = onOfflineRetry,
            onOpenNetworkProxy = onOpenNetworkProxy,
            networkProxyLabelRes = networkProxyLabelRes,
        )
    }
}

/** Clears feedback for the prior saved profile while preserving unrelated sign-in errors. */
private class OnboardingSavedProfileNotice(
    private val errorRes: Int?,
    private val onImportErrorChange: (Int?) -> Unit,
) {
    fun clear() {
        if (errorRes == SignInStep.SavedNotOpened.messageRes) onImportErrorChange(null)
    }

    fun beforeAmber(start: () -> Unit): () -> Unit =
        {
            clear()
            start()
        }

    fun beforeRemoteSigner(start: (RemoteSignerEntry) -> Unit): (RemoteSignerEntry) -> Unit =
        { entry ->
            clear()
            start(entry)
        }
}

/** Flexible monochrome mark above a 520 dp action column; no editor or outgoing IME owns this screen. */
@Suppress("FunctionNaming", "LongMethod", "LongParameterList")
@Composable
internal fun WelcomeScreen(
    busy: Boolean,
    creatingIdentity: Boolean,
    onSignIn: () -> Unit,
    onSignUp: () -> Unit,
    savedAccounts: List<OnboardingSavedAccountUi>,
    reactivatingAccountLabel: String?,
    onContinueWithSavedAccount: (String) -> Unit,
    onRecoverSavedAccount: (String) -> Unit,
    offlineErrorVisible: Boolean,
    onOfflineRetry: () -> Unit,
    onBack: (() -> Unit)? = null,
    directory: DirectoryDraft? = null,
    onOpenNetworkProxy: (() -> Unit)? = null,
    @StringRes networkProxyLabelRes: Int? = null,
    contentWindowInsets: WindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout),
) {
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        contentWindowInsets = contentWindowInsets,
        topBar = {
            ScaffoldTopBarWithNoticeSlot(contentWindowInsets) {
                WelcomeTopBarContent(onBack, onOpenNetworkProxy, busy, networkProxyLabelRes, contentWindowInsets)
            }
        },
    ) { contentPadding ->
        Column(
            Modifier
                .fillMaxSize()
                .nativePageBody(contentPadding)
                .padding(contentPadding)
                .consumeWindowInsets(contentPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                val availableHeight = (maxHeight - WhiteNoiseSpacing.CompactScreenMargin * 2).coerceAtLeast(0.dp)
                val markWidth =
                    minOf(
                        maxWidth.coerceAtMost(OnboardingMaxContentWidth) * 0.5f,
                        availableHeight * WELCOME_MARK_ASPECT_RATIO,
                    )
                Icon(
                    painterResource(R.drawable.ic_white_noise_mark),
                    stringResource(R.string.app_name),
                    modifier =
                        Modifier
                            .size(markWidth, markWidth / WELCOME_MARK_ASPECT_RATIO)
                            .testTag("onboarding.welcome.mark"),
                )
            }
            SettingsNativeViewport { viewport ->
                val hasSavedAccounts = savedAccounts.isNotEmpty()
                val hasContinuableSavedAccount =
                    primarySavedAccount(savedAccounts, reactivatingAccountLabel)?.isDestructiveAction == false
                Column(
                    modifier =
                        Modifier
                            .then(
                                if (hasSavedAccounts || offlineErrorVisible) {
                                    Modifier.weight(1f, fill = false)
                                } else {
                                    Modifier
                                },
                            ).then(viewport)
                            .whiteNoiseVerticalScroll(rememberScrollState())
                            .widthIn(max = OnboardingMaxContentWidth)
                            .fillMaxWidth()
                            .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                            .padding(bottom = WhiteNoiseSpacing.PinnedActionInset),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
                ) {
                    OnboardingSavedAccountActions(
                        savedAccounts,
                        reactivatingAccountLabel,
                        !busy,
                        onContinueWithSavedAccount,
                        onRecoverSavedAccount,
                    )
                    if (offlineErrorVisible) OnboardingOfflineNotice(onOfflineRetry)
                    if (hasSavedAccounts) Spacer(Modifier.height(WhiteNoiseSpacing.Section - WhiteNoiseSpacing.Related))
                    directory?.Action(enabled = !busy)
                    WelcomeAuthActions(
                        hasContinuableSavedAccount = hasContinuableSavedAccount,
                        busy = busy,
                        creatingIdentity = creatingIdentity,
                        onSignIn = onSignIn,
                        onSignUp = onSignUp,
                    )
                }
            }
        }
    }
}

/**
 * Places Sign in and Sign up side-by-side below a healthy saved-profile card at normal font scales and widths,
 * and falls back to a full-width vertical stack on fresh installs, destructive saved actions, or large text.
 */
@Suppress("FunctionNaming")
@Composable
private fun WelcomeAuthActions(
    hasContinuableSavedAccount: Boolean,
    busy: Boolean,
    creatingIdentity: Boolean,
    onSignIn: () -> Unit,
    onSignUp: () -> Unit,
) {
    val density = LocalDensity.current
    val effectiveFontScale =
        density.fontScale * (MaterialTheme.typography.labelLarge.fontSize.value / BASE_LABEL_LARGE_SP)
    val textMeasurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelLarge
    val signInLabel = stringResource(R.string.onboarding_login)
    val signUpLabel = stringResource(R.string.onboarding_sign_up)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val availableLabelWidthPx =
            with(density) {
                ((maxWidth - Dimens.spaceSm) / 2 - SIDE_BY_SIDE_BUTTON_HORIZONTAL_PADDING)
                    .coerceAtLeast(0.dp)
                    .roundToPx()
            }
        val labelsFitSideBySide =
            availableLabelWidthPx > 0 &&
                listOf(signInLabel, signUpLabel).all { label ->
                    textMeasurer
                        .measure(text = label, style = labelStyle, maxLines = 1, softWrap = false)
                        .size.width <= availableLabelWidthPx
                }
        val sideBySide =
            hasContinuableSavedAccount &&
                effectiveFontScale < SIDE_BY_SIDE_MAX_FONT_SCALE &&
                maxWidth >= SIDE_BY_SIDE_MIN_WIDTH &&
                labelsFitSideBySide
        if (sideBySide) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
                WelcomeSignInButton(busy = busy, onSignIn = onSignIn, modifier = Modifier.weight(1f))
                WelcomeSignUpButton(
                    demoted = true,
                    busy = busy,
                    creatingIdentity = creatingIdentity,
                    onSignUp = onSignUp,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
                WelcomeSignInButton(busy = busy, onSignIn = onSignIn, modifier = Modifier.fillMaxWidth())
                WelcomeSignUpButton(
                    demoted = hasContinuableSavedAccount,
                    busy = busy,
                    creatingIdentity = creatingIdentity,
                    onSignUp = onSignUp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/** Secondary Sign in button with its native surface contour and subdued AMOLED outline. */
@Suppress("FunctionNaming")
@Composable
private fun WelcomeSignInButton(
    busy: Boolean,
    onSignIn: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val signInBorder = amoledSecondaryOutlineBorder(!busy)
    val signInContour =
        rememberSettingsNativeSurface(
            destination = "welcome-sign-in",
            shape = ButtonDefaults.shape,
            strokeColor = (signInBorder.brush as? SolidColor)?.value ?: Color.Unspecified,
        ).first
    WhiteNoiseOutlinedButton(
        onClick = onSignIn,
        enabled = !busy,
        border = signInBorder,
        colors = amoledSecondaryOutlinedButtonColors(),
        modifier = modifier.then(signInContour).testTag("onboarding.welcome.sign_in"),
    ) { Text(stringResource(R.string.onboarding_login)) }
}

/**
 * Welcome Sign up button: filled primary when no continuable saved account exists, demoted to outlined when a
 * healthy saved-profile card holds primary emphasis.
 */
@Suppress("FunctionNaming")
@Composable
private fun WelcomeSignUpButton(
    demoted: Boolean,
    busy: Boolean,
    creatingIdentity: Boolean,
    onSignUp: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val signUpBorder =
        if (demoted) {
            amoledSecondaryOutlineBorder(!busy || creatingIdentity)
        } else {
            amoledOutlineBorder(!busy || creatingIdentity)
        }
    val signUpContour =
        rememberSettingsNativeSurface(
            destination = "welcome-sign-up",
            shape = ButtonDefaults.shape,
            strokeColor = (signUpBorder?.brush as? SolidColor)?.value ?: Color.Unspecified,
        ).first
    val buttonModifier = modifier.then(signUpContour).testTag("onboarding.welcome.sign_up")
    if (demoted) {
        WhiteNoiseOutlinedButton(
            onClick = onSignUp,
            enabled = !busy,
            loading = creatingIdentity,
            loadingLabel = stringResource(R.string.creating_identity_title),
            border = requireNotNull(signUpBorder),
            colors = amoledSecondaryOutlinedButtonColors(creatingIdentity),
            modifier = buttonModifier,
        ) { Text(stringResource(R.string.onboarding_sign_up)) }
    } else {
        WhiteNoiseButton(
            onClick = onSignUp,
            enabled = !busy,
            loading = creatingIdentity,
            loadingLabel = stringResource(R.string.creating_identity_title),
            modifier = buttonModifier,
        ) { Text(stringResource(R.string.onboarding_sign_up)) }
    }
}

/** Existing offline retry action in the shared callout; it remains reachable in the scrolling action column. */
@Suppress("FunctionNaming")
@Composable
internal fun OnboardingOfflineNotice(
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth().testTag(ONBOARDING_OFFLINE_NOTICE_TAG)) {
        WhiteNoiseCallout(
            text = stringResource(R.string.onboarding_offline_setup_message),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        TextButton(onClick = onRetry, modifier = Modifier.align(Alignment.End)) { Text(stringResource(R.string.retry)) }
    }
}

/** Top bar content for [WelcomeScreen]: shows Add profile back bar or pre-login Network & proxy trigger. */
@Suppress("FunctionNaming")
@Composable
private fun WelcomeTopBarContent(
    onBack: (() -> Unit)?,
    onOpenNetworkProxy: (() -> Unit)?,
    busy: Boolean,
    @StringRes networkProxyLabelRes: Int?,
    contentWindowInsets: WindowInsets,
) {
    if (onBack != null) {
        WhiteNoiseTopBar(title = stringResource(R.string.add_profile), onBack = onBack)
    } else if (onOpenNetworkProxy != null) {
        WelcomeNetworkProxyBar(
            enabled = !busy,
            labelRes = networkProxyLabelRes ?: R.string.network_proxy_title,
            onOpenNetworkProxy = onOpenNetworkProxy,
            contentWindowInsets = contentWindowInsets,
        )
    }
}

/** Pre-login top action giving direct access to Tor/SOCKS5 settings before any sign-in traffic. */
@Suppress("FunctionNaming")
@Composable
private fun WelcomeNetworkProxyBar(
    enabled: Boolean,
    @StringRes labelRes: Int,
    onOpenNetworkProxy: () -> Unit,
    contentWindowInsets: WindowInsets,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(contentWindowInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(horizontal = WhiteNoiseSpacing.Related, vertical = 4.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OnboardingNetworkProxyAction(
            enabled = enabled,
            labelRes = labelRes,
            onClick = onOpenNetworkProxy,
            tag = "onboarding.welcome.network_proxy",
        )
    }
}

/** Compact top-bar button that opens pre-login Network & proxy settings from Welcome or Sign in. */
@Suppress("FunctionNaming")
@Composable
internal fun OnboardingNetworkProxyAction(
    enabled: Boolean,
    @StringRes labelRes: Int,
    onClick: (() -> Unit)?,
    tag: String,
    iconOnly: Boolean = false,
) {
    if (onClick == null) return
    if (iconOnly) {
        IconButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.testTag(tag),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_dns),
                contentDescription = stringResource(labelRes),
                modifier = Modifier.size(20.dp),
            )
        }
    } else {
        TextButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.testTag(tag),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_dns),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(stringResource(labelRes))
        }
    }
}

private const val WELCOME_MARK_ASPECT_RATIO = 598f / 460f
private const val BASE_LABEL_LARGE_SP = 14f
private const val SIDE_BY_SIDE_MAX_FONT_SCALE = 1.5f
private val SIDE_BY_SIDE_MIN_WIDTH = 300.dp
private val SIDE_BY_SIDE_BUTTON_HORIZONTAL_PADDING = 48.dp

/** Keep the proxy control available before any sign-in request. */
@Composable
@Suppress("FunctionNaming")
private fun SignInProxyAction(
    busy: Boolean,
    @StringRes networkProxyLabelRes: Int?,
    onOpenNetworkProxy: (() -> Unit)?,
) {
    OnboardingNetworkProxyAction(
        enabled = !busy,
        labelRes = networkProxyLabelRes ?: R.string.network_proxy_title,
        onClick = onOpenNetworkProxy,
        tag = "onboarding.sign_in.network_proxy",
        iconOnly = true,
    )
}
