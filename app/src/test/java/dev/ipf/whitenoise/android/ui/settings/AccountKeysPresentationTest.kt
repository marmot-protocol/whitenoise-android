package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.RemoteSignerHealth
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.ExplanationHost
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Presentation contract of Profile keys: the npub value row, the masked private key, and the isolated wipe action. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1600dp-mdpi")
class AccountKeysPresentationTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Context>()

    /**
     * The public key row shows the whole npub, grouped only where it is drawn (#3321): it is read as the contiguous
     * canonical value, never as its display groups, and never as the account hex.
     */
    @Test fun publicIdentityUsesNpubAndDoesNotRenderAccountIdHex() {
        render()
        composeRule.onNodeWithTag("profile_keys.public_key_value", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText(CANONICAL_NPUB).assertExists()
        composeRule.onNodeWithText(publicKeyDisplayGroups(CANONICAL_NPUB).joinToString(" ")).assertDoesNotExist()
        composeRule.onNodeWithText(ACCOUNT_HEX).assertDoesNotExist()
    }

    /** The private key starts hidden and announces that state; the copy and export rows follow it. */
    @Test fun privateKeyStartsHiddenWithCopyAndExportRowsBelow() {
        render()
        composeRule.onNodeWithContentDescription(app.getString(R.string.private_key_hidden)).assertExists()
        composeRule.onNodeWithContentDescription(app.getString(R.string.show_private_key)).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.copy_private_key)).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.export_encrypted_private_key)).assertExists()
        composeRule.onNodeWithTag("profile_keys.export_raw").assertExists()
    }

    /** Holding the public key value explains it in a sheet. */
    @Test fun holdingThePublicKeyExplainsIt() {
        render()
        composeRule.onNodeWithTag("profile_keys.public_key_value", useUnmergedTree = true).performTouchInput {
            longClick()
        }
        assertExplanation(R.string.explanation_account_keys_public_key)
    }

    /** Holding Sign out & wipe for a key stored here names the saved copy that signing in again needs (#6379). */
    @Test fun holdingTheWipeRowOfALocalKeyExplainsTheSavedCopyItNeeds() {
        render()
        holdWipeRow()
        assertExplanation(R.string.explanation_account_keys_wipe)
    }

    /** A signer account keeps its key in the signer app, so its wipe explanation never asks for a saved copy. */
    @Test fun holdingTheWipeRowOfASignerAccountExplainsSigningInThroughTheSigner() {
        render(localSigning = false)
        holdWipeRow()
        assertExplanation(R.string.explanation_account_keys_wipe_signer)
    }

    /** A remote signer, maybe on another device, gets the same signer explanation, never one placing the key here. */
    @Test fun holdingTheWipeRowOfARemoteSignerAccountExplainsSigningInThroughTheSigner() {
        val appState = render(localSigning = false)
        appState.remoteSigners.markWithoutSession(Any(), ACCOUNT_HEX, RemoteSignerHealth.Paired)
        val remoteSection = hasText(app.getString(R.string.remote_signer_owns_key), substring = true)
        composeRule.onNode(hasScrollAction()).performScrollToNode(remoteSection)
        holdWipeRow()
        assertExplanation(R.string.explanation_account_keys_wipe_signer)
    }

    /** Holding the masked private key, or its Explain action, explains it and leaves the key hidden. */
    @Test fun holdingThePrivateKeyExplainsItWithoutRevealingIt() {
        render()
        val hidden = app.getString(R.string.private_key_hidden)
        val explain =
            composeRule
                .onNodeWithContentDescription(hidden)
                .fetchSemanticsNode()
                .config[SemanticsActions.CustomActions]
                .single { it.label == app.getString(R.string.explanation_action_explain) }
        composeRule.runOnIdle { assertTrue(explain.action()) }
        assertExplanation(R.string.explanation_account_keys_private_key)
        composeRule.onNodeWithContentDescription(hidden).assertExists()
        composeRule.onNodeWithTag("profile_keys.private_key_value", useUnmergedTree = true).performTouchInput {
            longClick()
        }
        assertExplanation(R.string.explanation_account_keys_private_key)
        composeRule.onNodeWithContentDescription(hidden).assertExists()
    }

    @Test fun privateKeyPurposeFollowsWarningAndPrecedesExports() {
        render()
        val warning =
            composeRule.onNodeWithText(app.getString(R.string.profile_private_key_help)).fetchSemanticsNode()
        val purpose =
            composeRule.onNodeWithText(app.getString(R.string.profile_private_key_use_help)).fetchSemanticsNode()
        val export = composeRule.onNodeWithTag("profile_keys.export_raw").fetchSemanticsNode()
        assertTrue(warning.boundsInRoot.bottom <= purpose.boundsInRoot.top)
        assertTrue(purpose.boundsInRoot.bottom <= export.boundsInRoot.top)
    }

    /** Adding decorative glyphs keeps the labelled backup actions independently clickable. */
    @Test fun backupActionLabelsKeepTheirCallbacks() {
        var copies = 0
        var exports = 0
        var hides = 0
        composeRule.setUiOtherContent {
            EncryptedBackupResultDialog(
                backup = "ncryptsec1syntheticbackup",
                copied = true,
                onCopy = { copies++ },
                onExport = { exports++ },
                onHide = { hides++ },
            )
        }
        composeRule.onNodeWithText(app.getString(R.string.copied)).performClick()
        composeRule.onNodeWithText(app.getString(R.string.export)).performClick()
        composeRule.onNodeWithText(app.getString(R.string.hide)).performClick()
        composeRule.waitForIdle()
        assertEquals(1, copies)
        assertEquals(1, exports)
        assertEquals(1, hides)
    }

    /** The destructive wipe action renders after the export group with visible section separation. */
    @Test fun destructiveActionIsRenderedAfterExportsWithSectionSeparation() {
        render()
        val exportNode = composeRule.onNodeWithTag("profile_keys.export_raw").assertIsDisplayed().fetchSemanticsNode()
        val wipeNode = composeRule.onNodeWithTag(WIPE_ACTION_TAG).assertIsDisplayed().fetchSemanticsNode()
        assertTrue(
            "The destructive action must render after the exports",
            exportNode.boundsInRoot.top < wipeNode.boundsInRoot.top,
        )
        val dangerGap = wipeNode.boundsInRoot.top - exportNode.boundsInRoot.bottom
        val minimumDangerGap = with(composeRule.density) { 20.dp.toPx() }
        assertTrue("The destructive action needs visible section separation", dangerGap >= minimumDangerGap)
    }

    /** Tapping the raw export opens the consequence dialog whose confirm is destructive. */
    @Test fun rawExportAsksBeforeWriting() {
        render()
        composeRule.onNodeWithTag("profile_keys.export_raw").performClick()
        composeRule.onNodeWithText(app.getString(R.string.keep_your_private_key_safe)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.cancel)).performClick()
        composeRule.onNodeWithText(app.getString(R.string.keep_your_private_key_safe)).assertDoesNotExist()
    }

    /** An Amber-signed account sees the Amber callout instead of the private key and export groups. */
    @Test fun amberAccountsSeeTheCalloutInsteadOfKeyGroups() {
        render(localSigning = false)
        composeRule.onNodeWithText(app.getString(R.string.profile_private_key_use_help)).assertDoesNotExist()
        composeRule.onNodeWithTag("profile_keys.amber_info").assertExists()
        composeRule.onNodeWithText(app.getString(R.string.copy_private_key)).assertDoesNotExist()
        composeRule.onNodeWithTag("profile_keys.export_raw").assertDoesNotExist()
    }

    /** At 200 % in RTL the wipe action still clears the navigation bar plus content spacing. */
    @Test
    @Config(sdk = [36], qualifiers = "en-w360dp-h640dp-mdpi")
    fun largeFontRtlKeepsTerminalActionInsideTheSafeViewport() {
        render(
            fontScale = 2f,
            layoutDirection = LayoutDirection.Rtl,
            contentWindowInsets = WindowInsets(bottom = NAVIGATION_BAR_BOTTOM),
        )
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag(WIPE_ACTION_TAG))
        val wipe = composeRule.onNodeWithTag(WIPE_ACTION_TAG).assertIsDisplayed().fetchSemanticsNode()
        val rootBottom =
            composeRule
                .onRoot()
                .fetchSemanticsNode()
                .boundsInRoot.bottom
        val safeBottomGap = rootBottom - wipe.boundsInRoot.bottom
        val minimumSafeBottomGap = with(composeRule.density) { (NAVIGATION_BAR_BOTTOM + 16.dp).toPx() }
        assertTrue(
            "The terminal action must clear the navigation bar plus content spacing",
            safeBottomGap >= minimumSafeBottomGap,
        )
    }

    @Test fun identityNamesSigningMethodAndSessionBeforeTheKeyActions() {
        render()
        composeRule.onNodeWithTag("profile_keys.identity").assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.account_keys_local_signing)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.account_keys_session_running)).assertIsDisplayed()
    }

    @Test fun regularSignOutCanBeCancelledWithoutStartingTeardown() {
        val appState = render(localSigning = false)
        composeRule.onNodeWithTag("profile_keys.sign_out").performClick()
        composeRule.onNodeWithTag("profile_keys.signout_invitation_keys").assertIsDisplayed()
        composeRule
            .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        composeRule.onNodeWithTag("profile_keys.signout_invitation_keys").assertDoesNotExist()
        composeRule.onNodeWithTag("profile_keys.sign_out").assertIsDisplayed()
        assertEquals(ACCOUNT_REF, appState.activeAccountRef)
        assertFalse(appState.signOutInProgress)
        assertFalse(appState.accounts.single().signedOut)
    }

    /** Composes the surface under test with the given fixture. */
    private fun render(
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        contentWindowInsets: WindowInsets = WindowInsets(0.dp),
        localSigning: Boolean = true,
    ): WhiteNoiseAppState {
        val appState = appStateWithNpub(CANONICAL_NPUB, localSigning)
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, fontScale),
                LocalLayoutDirection provides layoutDirection,
            ) {
                WhiteNoiseTheme {
                    ExplanationHost {
                        AccountKeysScreen(appState = appState, onBack = {}, contentWindowInsets = contentWindowInsets)
                    }
                }
            }
        }
        return appState
    }

    /** Scrolls to the Sign out & wipe row and holds it, which explains it without starting the wipe. */
    private fun holdWipeRow() {
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag(WIPE_ACTION_TAG))
        composeRule.onNodeWithTag(WIPE_ACTION_TAG).performTouchInput { longClick() }
    }

    private fun assertExplanation(body: Int) {
        composeRule.onNodeWithTag("explanation.sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("explanation.body").assertTextEquals(app.getString(body))
    }

    private fun appStateWithNpub(
        npub: String,
        localSigning: Boolean,
    ): WhiteNoiseAppState {
        val appState =
            UiOtherFixtures.appState(
                app,
                ACCOUNT_REF,
                accounts = listOf(activeAccount(localSigning)),
                draftStore = DraftStore.forContext(app),
            )
        seedNpub(appState, ACCOUNT_HEX, npub)
        return appState
    }

    private fun activeAccount(localSigning: Boolean) =
        UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_HEX).copy(
            localSigning = localSigning,
            externalSigning = !localSigning,
        )

    private fun seedNpub(
        appState: WhiteNoiseAppState,
        accountIdHex: String,
        npub: String,
    ) {
        val cache = appState.profiles.npubs
        cache.put(accountIdHex, npub)
    }

    private companion object {
        const val ACCOUNT_REF = "personal"
        const val ACCOUNT_HEX = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        const val CANONICAL_NPUB = "npub1qy352hw5xrsq5k6x5t5vnpqx4lhfv3q8jqk9x0h5q6x5t5vnpq"
        val NAVIGATION_BAR_BOTTOM = 48.dp
    }
}
