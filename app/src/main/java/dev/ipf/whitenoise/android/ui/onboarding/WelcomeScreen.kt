package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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
import dev.ipf.whitenoise.android.ui.settings.SettingsNativeViewport
import dev.ipf.whitenoise.android.ui.settings.rememberSettingsNativeSurface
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
) {
    var signingIn by signingInState
    val busy = creatingIdentity || signingInBusy || loggingInWithAmber || reactivatingAccountLabel != null
    if (signingIn) {
        SignInContent(
            identity = identity,
            busy = busy,
            errorRes = importErrorRes,
            offlineErrorVisible = offlineErrorVisible,
            onOfflineRetry = onOfflineRetry,
            onIdentityChange = onIdentityChange,
            onErrorChange = onImportErrorChange,
            onBack = {
                onOfflineErrorDismiss()
                signingIn = false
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
            onLoginWithAmber = onLoginWithAmber,
            onUseRemoteSigner = onUseRemoteSigner,
            groupSignerOptions = true,
        )
    } else {
        WelcomeScreen(
            busy = busy,
            creatingIdentity = creatingIdentity,
            onSignIn = {
                onOfflineErrorDismiss()
                signingIn = true
            },
            onSignUp = onCreateIdentity,
            savedAccounts = savedAccounts,
            reactivatingAccountLabel = reactivatingAccountLabel,
            onContinueWithSavedAccount = onContinueWithSavedAccount,
            onRecoverSavedAccount = onRecoverSavedAccount,
            offlineErrorVisible = offlineErrorVisible,
            onOfflineRetry = onOfflineRetry,
        )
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
) {
    val contentWindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        contentWindowInsets = contentWindowInsets,
        topBar = {
            // The bar is absent on first run, so the shared bar slot keeps the top inset for the content and
            // places app banners below the bar when there is one (#3312).
            ScaffoldTopBarWithNoticeSlot(contentWindowInsets) {
                if (onBack != null) {
                    WhiteNoiseTopBar(title = stringResource(R.string.add_profile), onBack = onBack)
                }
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
                val signInBorder = amoledSecondaryOutlineBorder(!busy)
                val signInContour =
                    rememberSettingsNativeSurface(
                        destination = "welcome-sign-in",
                        shape = ButtonDefaults.shape,
                        strokeColor = (signInBorder.brush as? SolidColor)?.value ?: Color.Unspecified,
                    ).first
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
                    WhiteNoiseOutlinedButton(
                        onClick = onSignIn,
                        enabled = !busy,
                        border = signInBorder,
                        colors = amoledSecondaryOutlinedButtonColors(),
                        modifier = Modifier.fillMaxWidth().then(signInContour).testTag("onboarding.welcome.sign_in"),
                    ) {
                        Text(stringResource(R.string.onboarding_login))
                    }
                    WelcomeSignUpButton(
                        demoted = hasContinuableSavedAccount,
                        busy = busy,
                        creatingIdentity = creatingIdentity,
                        onSignUp = onSignUp,
                    )
                }
            }
        }
    }
}

/**
 * Welcome Sign up button: filled primary when no saved account exists, demoted to outlined when a saved-account
 * Continue CTA already holds primary emphasis.
 */
@Suppress("FunctionNaming")
@Composable
private fun WelcomeSignUpButton(
    demoted: Boolean,
    busy: Boolean,
    creatingIdentity: Boolean,
    onSignUp: () -> Unit,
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
    val modifier = Modifier.fillMaxWidth().then(signUpContour).testTag("onboarding.welcome.sign_up")
    if (demoted) {
        WhiteNoiseOutlinedButton(
            onClick = onSignUp,
            enabled = !busy,
            loading = creatingIdentity,
            loadingLabel = stringResource(R.string.creating_identity_title),
            border = requireNotNull(signUpBorder),
            colors = amoledSecondaryOutlinedButtonColors(creatingIdentity),
            modifier = modifier,
        ) { Text(stringResource(R.string.onboarding_sign_up)) }
    } else {
        WhiteNoiseButton(
            onClick = onSignUp,
            enabled = !busy,
            loading = creatingIdentity,
            loadingLabel = stringResource(R.string.creating_identity_title),
            modifier = modifier,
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

private const val WELCOME_MARK_ASPECT_RATIO = 598f / 460f
