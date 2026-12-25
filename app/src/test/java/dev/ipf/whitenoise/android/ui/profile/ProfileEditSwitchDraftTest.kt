package dev.ipf.whitenoise.android.ui.profile

import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.exclusively
import dev.ipf.whitenoise.android.state.forgetAccountLeftovers
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A profile save that an account switch overtakes keeps its draft, and only for the account it belongs to. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ProfileEditSwitchDraftTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val app =
        profilePortTestState(
            context,
            "alice",
            ACCOUNT_A,
            additionalAccounts = listOf(UiOtherFixtures.account("bob", ACCOUNT_B)),
        )
    private val answer = CompletableDeferred<UserProfileMetadataFfi?>()
    private var publications = 0

    /** Bob sees nothing of Alice's failure, and Alice finds her text and the reason when she edits again. */
    @Test fun aSaveThatFailsAfterASwitchIsOfferedAgainToItsAccount() {
        composeRule.setUiOtherContent {
            ProfileEditScreen(
                appState = app,
                onBack = {},
                cachedProfile = { profilePortTestMetadata(if (it == ACCOUNT_A) "Alice" else "Bob") },
                loadProfile = { awaitCancellation() },
                publishProfile = {
                    publications++
                    answer.await()
                },
                resolveAddress = { null },
                resolveLightning = { true },
            )
        }
        composeRule.onNodeWithTag("profile.edit").performClick()
        nameField().performTextReplacement("Submitted Alice")
        composeRule.onNodeWithTag("profile.save").performClick()
        composeRule.waitUntil { publications == 1 }
        composeRule.runOnIdle { switchTo("bob") }
        answer.completeExceptionally(IllegalStateException("connect relays failed"))
        composeRule.runOnIdle { assertNull(app.toast) }
        composeRule.onNodeWithTag("profile.edit").performClick()
        nameField().assertTextContains("Bob")

        composeRule.runOnIdle { switchTo("alice") }
        nameField().assertTextContains("Alice")
        composeRule.onNodeWithTag("profile.edit").performClick()
        nameField().assertTextContains("Submitted Alice")
        composeRule
            .onNodeWithText(context.getString(R.string.profile_publish_failed))
            .performScrollTo()
            .assertIsDisplayed()
    }

    /** A save that still waited its turn is not published after the switch, and its text stays. */
    @Test fun aSaveNotYetSentAtTheSwitchKeepsItsDraft() {
        val earlier = CompletableDeferred<Unit>()
        app.launchMutation { app.profileSave.exclusively(ACCOUNT_A) { earlier.await() } }
        submit()
        switchTo("bob")
        earlier.complete(Unit)
        idle()
        assertEquals(0, publications)
        assertNull(app.toast)
        assertNull(app.profileSave.presentation)
        switchTo("alice")
        assertEquals(DRAFT, app.profileSave.presentation?.draft)
    }

    /** A draft that had already been refused when the user switched away is still there on the way back. */
    @Test fun aRejectedDraftSurvivesASwitch() {
        submit()
        answer.complete(null)
        idle()
        switchTo("bob")
        switchTo("alice")
        assertEquals(DRAFT, app.profileSave.presentation?.draft)
        app.profileSave.discardRejectedDraft()
        switchTo("bob")
        switchTo("alice")
        assertNull(app.profileSave.presentation?.draft)
    }

    /** The kept draft takes over what changed elsewhere in the fields the user did not touch. */
    @Test fun aKeptDraftFollowsTheNewerProfile() {
        submit()
        switchTo("bob")
        answer.complete(null)
        idle()
        switchTo("alice")
        val kept = app.profileSave.presentation
        assertTrue(app.profileSave.acceptsLoad(checkNotNull(app.profileSave.owner), kept))
        app.profileSave.refresh(kept, SHOWN.copy(about = "Newer biography"))
        assertEquals(DRAFT.copy(about = "Newer biography"), app.profileSave.presentation?.draft)
    }

    /** Coming back while the save still runs shows it as running and tells how it ended. */
    @Test fun returningDuringTheSaveShowsItAndItsFailure() {
        submit()
        switchTo("bob")
        switchTo("alice")
        assertEquals(true, app.profileSave.presentation?.pending)
        answer.complete(null)
        idle()
        assertEquals(false, app.profileSave.presentation?.pending)
        assertEquals(DRAFT, app.profileSave.presentation?.draft)
        assertEquals(AppText.Resource(R.string.toast_couldnt_publish_profile), app.toast?.title)
    }

    /** A save that went out after the switch leaves nothing to retry. */
    @Test fun aSaveThatSucceedsAfterASwitchLeavesNoDraft() {
        submit()
        switchTo("bob")
        answer.complete(DRAFT.metadata())
        idle()
        assertNull(app.toast)
        assertNull(app.transientNotice)
        switchTo("alice")
        assertNull(app.profileSave.presentation)
    }

    /** Signing out or wiping ends the draft, also for a failure that arrives after the same key signed in again. */
    @Test fun aForgottenAccountGetsNoDraftBack() {
        submit()
        app.forgetAccountLeftovers(ACCOUNT_A.uppercase())
        switchTo("bob")
        switchTo("alice")
        assertNull(app.profileSave.presentation)
        answer.complete(null)
        idle()
        assertNull(app.profileSave.presentation)
        assertNull(app.toast)
    }

    /** A failure from before the sign-out goes with the account as well. */
    @Test fun signingOutDropsAKeptDraft() {
        submit()
        switchTo("bob")
        answer.complete(null)
        idle()
        app.forgetAccountLeftovers(ACCOUNT_A)
        switchTo("alice")
        assertNull(app.profileSave.presentation)
    }

    /** Submits Alice's edit; [answer] decides how its publication ends. */
    private fun submit() {
        val intent = checkNotNull(app.profileSave.capture(app.profileSave.owner))
        val accepted =
            app.profileSave.submit(intent, SHOWN, DRAFT, DRAFT.metadata(SHOWN)) {
                publications++
                answer.await()
            }
        assertTrue(accepted)
        idle()
    }

    /** Runs the production order of a switch: the old account's state is cleared before the new one is active. */
    private fun switchTo(label: String) {
        app.clearCrossAccountCachesForTest()
        app.switchMediaSessionForTest(label)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun nameField() = composeRule.onNodeWithTag("profile.name_field").performScrollTo()

    private companion object {
        val ACCOUNT_A = "0a".repeat(32)
        val ACCOUNT_B = "0b".repeat(32)
        val SHOWN = ProfileEditDraft(displayName = "Alice", about = "Biography")
        val DRAFT = SHOWN.copy(displayName = "Submitted Alice")
    }
}
