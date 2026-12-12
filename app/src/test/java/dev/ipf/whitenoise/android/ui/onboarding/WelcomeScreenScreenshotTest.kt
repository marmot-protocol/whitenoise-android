package dev.ipf.whitenoise.android.ui.onboarding

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.text.TextRange
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** Welcome, retained-account recovery and masked Sign In across theme and adaptive states. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class WelcomeScreenScreenshotTest : ShotsComposeTest() {
    @Test fun welcomeLight() = render("welcome_light")

    @Test fun welcomeDark() = render("welcome_dark", dark = true)

    @Test fun welcomeAmoled() = render("welcome_amoled", dark = true, amoled = true)

    @Test fun retainedProfilesLight() = render("welcome_retained_profiles_light", retained = true)

    @Test fun retainedBusyLight() = render("welcome_retained_busy_light", retained = true, busy = true)

    /** Offline setup retry remains in the scrolling action column. */
    @Test fun welcomeOfflineLight() = render("welcome_offline_light", offline = true)

    /** Explicit chooser uses the shared sheet and 48 dp identity rows. */
    @Test fun retainedProfilesSheetLight() {
        render("welcome_retained_before_sheet", retained = true)
        composeRule.onNodeWithText("Choose profile").performClick()
        composeRule.onNode(hasText("Bob") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        composeRule
            .onNode(isDialog())
            .captureRoboImage("src/test/snapshots/welcome_retained_profiles_sheet_light.png")
    }

    @Config(qualifiers = "en-rUS-w1000dp-h780dp-mdpi")
    @Test
    fun welcomeTablet() = render("welcome_tablet")

    /** Welcome with retained profiles at 200% text and RTL. */
    @Test fun welcomeRtlLargeText() = render("welcome_retained_rtl_200", retained = true, rtl = true, scale = 2f)

    /** Both signers and the QR scanner are available before a key is entered. */
    @Test fun signInLight() {
        render("sign_in_light", signIn = true, amber = true)
        composeRule.onNodeWithText("nsec1…", useUnmergedTree = true).assertIsDisplayed()
        composeRule
            .onNodeWithText("Use a Nostr private key or a signer.", useUnmergedTree = true)
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
        composeRule.onNodeWithTag("onboarding.sign_in.private_key").assertIsDisplayed()
        composeRule.onNodeWithTag("onboarding.sign_in.scan").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithTag("onboarding.sign_in.remote_signer").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithTag("onboarding.sign_in.amber").assertIsDisplayed().assertIsEnabled()
        assertSignInAlignment()
    }

    /** At mdpi, the key action and signer group share edges and stay within one form-field gap. */
    private fun assertSignInAlignment() {
        val button = composeRule.onNodeWithTag("onboarding.sign_in.action").fetchSemanticsNode().boundsInRoot
        val remote = composeRule.onNodeWithTag("onboarding.sign_in.remote_signer").fetchSemanticsNode().boundsInRoot
        val amber = composeRule.onNodeWithTag("onboarding.sign_in.amber").fetchSemanticsNode().boundsInRoot
        assertEquals(button.left, remote.left, 0.5f)
        assertEquals(button.right, remote.right, 0.5f)
        assertEquals(remote.left, amber.left, 0.5f)
        assertEquals(remote.right, amber.right, 0.5f)
        assertTrue(remote.top - button.bottom in 0f..16f)
        assertTrue(amber.top - remote.bottom in 0f..8f)
    }

    /** All available sign-in options together on true black. */
    @Test fun signInAmoled() = render("sign_in_amoled", dark = true, amoled = true, signIn = true, amber = true)

    /** The in-place action and Android Back cancel only the first prompt. Up never cancels. */
    @Test fun amberBackOnlyDuringFirstPrompt() = checkAmberPrompt("sign_in_amber_request_amoled")

    /** The status and action scroll into view together without having to drag past the disabled form. */
    @Config(qualifiers = "de-rDE-w360dp-h780dp-mdpi")
    @Test
    fun amberCancelLargeText() = checkAmberPrompt("sign_in_amber_request_de_200", scale = 2f)

    private fun checkAmberPrompt(
        name: String,
        scale: Float = 1f,
    ) {
        var cancellations = 0
        lateinit var dispatcher: OnBackPressedDispatcher
        val stage = mutableStateOf(1)
        composeRule.setContent {
            dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            ShotsTheme(darkTheme = true, amoled = true, fontScale = scale) {
                OnboardingContent(
                    identity = "",
                    creatingIdentity = false,
                    signingInBusy = false,
                    onIdentityChange = {},
                    onCreateIdentity = {},
                    onImportIdentity = {},
                    loggingInWithAmber = true,
                    amberSignerAvailable = true,
                    amberSignInStage = stage.value,
                    onUseRemoteSigner = {},
                    onCancelAmberRequest = { cancellations++ },
                    onSignInCancelled = { error("Back left the form") },
                )
            }
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val back = composeRule.onNodeWithContentDescription(context.getString(R.string.back))
        back.assertIsNotEnabled()
        composeRule.onNodeWithTag("onboarding.sign_in.remote_signer").assertIsNotEnabled()
        val cancel = composeRule.onNodeWithText(context.getString(R.string.cancel))
        val status = composeRule.onNodeWithText(context.getString(R.string.amber_signin_waiting_request))
        status
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        cancel.assertIsDisplayed().assertIsEnabled()
        val bounds = cancel.fetchSemanticsNode().touchBoundsInRoot
        assertTrue(bounds.height >= 48f && bounds.width >= 48f)
        val root = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.bottom <= root.bottom - WhiteNoiseSpacing.Section.value)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
        cancel.performClick()
        composeRule.runOnIdle {
            assertEquals(1, cancellations)
            dispatcher.onBackPressed()
            assertEquals(2, cancellations)
            stage.value = 2
        }
        back.assertIsNotEnabled()
        cancel.assertDoesNotExist()
        composeRule.runOnIdle {
            dispatcher.onBackPressed()
            assertEquals(2, cancellations)
        }
    }

    @Test fun signInAmberBusyDark() =
        render(
            "sign_in_amber_busy_dark",
            signIn = true,
            amber = true,
            busy = true,
            dark = true,
        )

    /** Inline invalid key and signer row on true black. */
    @Test fun signInInvalidAmoled() =
        render(
            "sign_in_invalid_amoled",
            signIn = true,
            error = true,
            dark = true,
            amoled = true,
        )

    /** Rejection explains the required key without marking the existing masked draft as invalid. */
    @Test fun rejectedScanKeepsMaskedDraft() {
        showRejectedScan("fixture original identity")
        composeRule.onNodeWithTag("scan_result").captureRoboImage("src/test/snapshots/sign_in_rejected_scan_amoled.png")
    }

    /** A bad QR warns about the scan without invalidating the empty field. */
    @Test fun rejectedScanKeepsEmptyFieldNeutral() {
        showRejectedScan("")
        composeRule.onNodeWithTag("scan_result").captureRoboImage("src/test/snapshots/sign_in_empty_scan_amoled.png")
    }

    /** A public QR should explain the difference without revealing or criticising the existing entry. */
    @Test fun rejectedPublicScanKeepsMaskedDraft() {
        showRejectedScan("fixture original identity", publicKey = true)
        composeRule.onNodeWithTag("scan_result").captureRoboImage("src/test/snapshots/sign_in_public_scan_amoled.png")
    }

    /** Unsupported encrypted backups must leave the existing draft intact and suggest an importable key. */
    @Test fun encryptedBackupPreservesDraft() {
        showRejectedScan("fixture original identity", encrypted = true)
        composeRule
            .onNodeWithTag("scan_result")
            .captureRoboImage("src/test/snapshots/sign_in_encrypted_scan_amoled.png")
    }

    /** Long translated recovery instructions stay readable with maximum text scaling. */
    @Config(qualifiers = "de-rDE-w360dp-h780dp-mdpi")
    @Test
    fun encryptedBackupGermanLargeText() {
        showRejectedScan("fixture original identity", encrypted = true, scale = 2f)
        composeRule
            .onNodeWithTag("scan_result")
            .captureRoboImage("src/test/snapshots/sign_in_encrypted_scan_de_200.png")
    }

    /** Exercise the scanner callback with a private draft or empty field. */
    private fun showRejectedScan(
        draft: String,
        publicKey: Boolean = false,
        encrypted: Boolean = false,
        scale: Float = 1f,
    ) {
        val key = TextFieldState(draft)
        val error = mutableStateOf<Int?>(null)
        var deliver: ((String) -> Unit)? = null
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true, fontScale = scale) {
                Box(
                    Modifier
                        .testTag("scan_result")
                        .background(MaterialTheme.colorScheme.background)
                        .padding(WhiteNoiseSpacing.CompactScreenMargin),
                ) {
                    SignInKeyField(
                        key = key,
                        busy = false,
                        errorRes = error.value,
                        onIdentityChange = { error("Rejected scan replaced the draft") },
                        onErrorChange = { error.value = it },
                        onSubmit = { error("Unexpected submission") },
                        scannerContent = { _, scan -> deliver = scan },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("onboarding.sign_in.scan").performClick()
        val (raw, hint) =
            when {
                encrypted ->
                    "ncryptsec1" + "q".repeat(80) to
                        ApplicationProvider.getApplicationContext<Context>().getString(R.string.sign_in_scan_encrypted)
                publicKey ->
                    "npub1" + "q".repeat(58) to "This QR code contains a public key. Scan your private key instead."
                else -> "invalid fixture scan" to "Scan a QR code with a private key or signer link."
            }
        composeRule.runOnIdle { checkNotNull(deliver)(raw) }
        composeRule
            .onNodeWithText(hint)
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        composeRule
            .onNodeWithTag("onboarding.sign_in.private_key", useUnmergedTree = true)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
        assertEquals(draft, key.text.toString())
    }

    /** Confirm a successful scan without ever putting the payload in the announcement. */
    @Test fun scannedKeyAnnouncedUntilEdited() {
        val key = TextFieldState()
        val failure = mutableStateOf<Int?>(null)
        var deliver: ((String) -> Unit)? = null
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                Box(
                    Modifier
                        .testTag("scan_success")
                        .background(MaterialTheme.colorScheme.background)
                        .padding(WhiteNoiseSpacing.CompactScreenMargin),
                ) {
                    SignInKeyField(
                        key = key,
                        busy = false,
                        errorRes = failure.value,
                        onIdentityChange = {},
                        onErrorChange = { failure.value = it },
                        onSubmit = { error("Unexpected submission") },
                        scannerContent = { _, scan -> deliver = scan },
                    )
                }
            }
        }
        val hint = composeRule.onNodeWithText("Key scanned. Tap Sign in to continue.")
        val scan = composeRule.onNodeWithTag("onboarding.sign_in.scan")
        repeat(2) { attempt ->
            if (attempt == 1) composeRule.runOnIdle { failure.value = R.string.identity_entry_error_import_failed }
            scan.performClick()
            hint.assertDoesNotExist()
            composeRule.runOnIdle { checkNotNull(deliver)("nsec1" + "q".repeat(58)) }
            hint
                .assertIsDisplayed()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        }
        composeRule.onNodeWithTag("scan_success").captureRoboImage("src/test/snapshots/sign_in_key_scanned_amoled.png")
        composeRule.runOnIdle { key.edit { selection = TextRange.Zero } }
        hint.assertIsDisplayed()
        composeRule.onNodeWithTag("onboarding.sign_in.private_key").performTextClearance()
        hint.assertDoesNotExist()
    }

    /** A masked signer link identifies its destination before the user commits. */
    @Test fun maskedSignerLink() {
        render("sign_in_signer_link_amoled", dark = true, amoled = true, signIn = true, signerLink = true)
        composeRule.onNodeWithText("Bunker link").assertIsDisplayed()
        composeRule
            .onNodeWithText("Sign in to pair with your signer.")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }

    /** Form wrapping at 200% with the optional signer action. */
    @Test fun signInRtlLargeText() = render("sign_in_rtl_200", signIn = true, amber = true, rtl = true, scale = 2f)

    /** The localized key label and both input affordances must fit together at 200%. */
    @Config(qualifiers = "de-rDE-w360dp-h780dp-mdpi")
    @Test
    fun signInPasteLargeText() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("sample", "test"))
        try {
            render("sign_in_paste_de_200", signIn = true, amber = true, scale = 2f)
            composeRule.onNodeWithContentDescription(context.getString(R.string.paste)).assertIsDisplayed()
            composeRule.onNodeWithTag("onboarding.sign_in.scan").assertIsDisplayed().assertIsEnabled()
        } finally {
            clipboard.clearPrimaryClip()
        }
    }

    private fun render(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        retained: Boolean = false,
        busy: Boolean = false,
        offline: Boolean = false,
        signIn: Boolean = false,
        signerLink: Boolean = false,
        amber: Boolean = false,
        error: Boolean = false,
        rtl: Boolean = false,
        scale: Float = 1f,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = scale, rtl = rtl) {
                OnboardingContent(
                    identity =
                        when {
                            signerLink -> "bunker://test?relay=wss://signer.example"
                            error -> "invalid"
                            else -> ""
                        },
                    creatingIdentity = false,
                    signingInBusy = signIn && busy && !amber,
                    onIdentityChange = {},
                    onCreateIdentity = {},
                    onImportIdentity = {},
                    importErrorRes = if (error) R.string.identity_entry_error_invalid_key else null,
                    offlineErrorVisible = offline,
                    loggingInWithAmber = amber && busy,
                    amberSignInStage = if (amber && busy) 2 else null,
                    amberSignerAvailable = amber,
                    savedAccounts = if (retained) listOf(saved("Alice"), saved("Bob")) else emptyList(),
                    reactivatingAccountLabel = if (retained && busy) "Alice" else null,
                    onUseRemoteSigner = {},
                    signingInState = remember { mutableStateOf(signIn) },
                )
            }
        }
        if (!signIn && !retained && !offline) composeRule.assertWelcomeActionsAtBottom()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    private fun saved(name: String) = OnboardingSavedAccountUi(name, name, name, "npub1…$name", null)
}
