package dev.ipf.whitenoise.android.ui.onboarding

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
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
        val key = TextFieldState("fixture original identity")
        val error = mutableStateOf<Int?>(null)
        var deliver: ((String) -> Unit)? = null
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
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
        composeRule.runOnIdle { checkNotNull(deliver)("invalid fixture scan") }
        composeRule.onNodeWithText("Enter a valid Nostr private key.").assertIsDisplayed()
        assertEquals("fixture original identity", key.text.toString())
        composeRule.onNodeWithTag("scan_result").captureRoboImage("src/test/snapshots/sign_in_rejected_scan_amoled.png")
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
        amber: Boolean = false,
        error: Boolean = false,
        rtl: Boolean = false,
        scale: Float = 1f,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = scale, rtl = rtl) {
                OnboardingContent(
                    identity = if (error) "invalid" else "",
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
