package dev.ipf.whitenoise.android.ui.profile

import android.content.Context
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockListSubscriptionInterface
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.reconcileCachedAccountsAfterSignOut
import dev.ipf.whitenoise.android.state.retireDeviceUnlinkedNotice
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

/**
 * The profile sheet's Follow and Block rows open on the answer the app already holds in memory: the active account's
 * follow list and the live block-list mirror. The first composed frame shows the settled label, enabled, without a
 * spinner; the binding read only confirms it in the background.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ProfileSheetRelationshipFirstFrameTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var app: WhiteNoiseAppState? = null
    private val io = QueuedIo()
    private val profileOpen = mutableStateOf(true)

    @After
    fun stopMirror() {
        app?.runtimeMirrors?.blocks?.stop()
    }

    /** A followed person's sheet offers Remove contact, enabled and without a spinner, on its first frame. */
    @Test fun followedPersonOpensOnRemoveContact() {
        show(followed = FollowedPeople.of(listOf(TARGET_HEX), SELF_HEX, ACCOUNT_REF, CURRENT_REVISION))
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
        assertNoSpinner(PROFILE_FOLLOW_ACTION_TAG)
        // The next frame runs the confirmation effect; a seeded row must not turn into a spinner while it reads.
        composeRule.mainClock.advanceTimeByFrame()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
        assertNoSpinner(PROFILE_FOLLOW_ACTION_TAG)
        settle()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
    }

    /** While the confirmation read is still inside the binding, the seeded row stays usable and spinner-free. */
    @Test fun followedPersonKeepsRemoveContactWhileTheReadIsOut() {
        val runtime = FollowReadRuntime()
        val followed = FollowedPeople.of(listOf(TARGET_HEX), SELF_HEX, ACCOUNT_REF, CURRENT_REVISION)
        show(followed = followed, native = runtime)
        composeRule.mainClock.advanceTimeByFrame()
        shadowOf(Looper.getMainLooper()).idle()
        check(io.hasPending) { "The confirmation read never left the main thread" }
        // Draw a frame with the read out, so a loading state set when it started would show here.
        composeRule.mainClock.advanceTimeByFrame()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
        assertNoSpinner(PROFILE_FOLLOW_ACTION_TAG)
        settle()
        check(runtime.readEntered) { "The held IO turn was not the follow read" }
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
    }

    /** A read list that does not hold the person answers "not followed" at once, so Add contact is usable. */
    @Test fun unfollowedPersonOpensOnEnabledAddContact() {
        show(followed = FollowedPeople.of(emptyList(), SELF_HEX, ACCOUNT_REF, CURRENT_REVISION))
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_follow)
        assertNoSpinner(PROFILE_FOLLOW_ACTION_TAG)
    }

    /** Another account's list must not answer for the active one: the row waits for the binding read instead. */
    @Test fun anotherAccountsFollowListDoesNotSeedTheRow() {
        show(followed = FollowedPeople.of(listOf(TARGET_HEX), SELF_HEX, "bob", CURRENT_REVISION))
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_follow, enabled = false)
    }

    /**
     * A list read under another relationship revision, such as one read before a follow change whose refresh is still
     * out, must not offer the action that change replaced: the row waits for the binding read instead.
     */
    @Test fun followListFromAnotherRelationshipRevisionDoesNotSeedTheRow() {
        show(followed = FollowedPeople.of(emptyList(), SELF_HEX, ACCOUNT_REF, STALE_REVISION))
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_follow, enabled = false)
    }

    /** Without a held follow list the row stays disabled until the binding read returns, then offers its answer. */
    @Test fun unknownRowBecomesUsableOnceTheReadReturns() {
        val native = FollowReadRuntime(cachedFollowing = true)
        show(followed = FollowedPeople.None, native = native)
        composeRule.mainClock.advanceTimeByFrame()
        shadowOf(Looper.getMainLooper()).idle()
        check(io.hasPending) { "The first read never left the main thread" }
        composeRule.mainClock.advanceTimeByFrame()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_follow, enabled = false)

        settle()
        check(native.readEntered) { "The held IO turn was not the follow read" }
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
        assertNoSpinner(PROFILE_FOLLOW_ACTION_TAG)
    }

    /** A read that fails leaves the seeded row on its answer, usable and without a notice. */
    @Test fun failedReadKeepsTheSeededRow() {
        val native = FollowReadRuntime(cachedFollowing = false, failRead = true)
        val followed = FollowedPeople.of(listOf(TARGET_HEX), SELF_HEX, ACCOUNT_REF, CURRENT_REVISION)
        show(followed = followed, native = native)
        settle()
        check(native.readEntered) { "The follow read never reached the runtime" }
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
        assertNoSpinner(PROFILE_FOLLOW_ACTION_TAG)
        assertNull(app?.toast)
    }

    /** With the native call held, the row already offers the opposite action, labelled and enabled. */
    @Test fun heldFollowWriteAlreadyOffersRemoveContact() {
        val native = FollowReadRuntime(cachedFollowing = false)
        show(followed = FollowedPeople.of(emptyList(), SELF_HEX, ACCOUNT_REF, CURRENT_REVISION), native = native)
        settle()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_follow)
        tapFollow()
        settle()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
        assertEquals(listOf("followUser"), native.writes)
        // Contact lists and pickers re-read on this revision, so they keep the confirmed state until the write ends.
        assertEquals(CURRENT_REVISION, app?.relationshipRevision)

        native.cachedFollowing = true
        native.finishWrite(listOf(TARGET_HEX))
        settle()
        assertEquals(CURRENT_REVISION + 1, app?.relationshipRevision)
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
        assertNoSpinner(PROFILE_FOLLOW_ACTION_TAG)
    }

    /** Holds the first write through a reversal and reopen, then checks both native requests complete in order. */
    @Test fun rapidTapsKeepTheLatestChoiceAcrossClosingAndReopeningTheSheet() {
        val native = FollowReadRuntime(cachedFollowing = false)
        show(followed = FollowedPeople.of(emptyList(), SELF_HEX, ACCOUNT_REF, CURRENT_REVISION), native = native)
        settle()
        tapFollow()
        settle()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
        assertEquals(listOf("followUser"), native.writes)
        assertEquals(CURRENT_REVISION, app?.relationshipRevision)

        tapFollow()
        settle()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_follow)
        assertEquals(listOf("followUser"), native.writes)

        composeRule.runOnIdle { profileOpen.value = false }
        settle()
        composeRule.runOnIdle { profileOpen.value = true }
        settle()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_follow)

        native.finishWrite(listOf(TARGET_HEX))
        settle()
        assertEquals(listOf("followUser", "unfollowUser"), native.writes)
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_follow)
        native.finishWrite(emptyList())
        settle()
        assertEquals(CURRENT_REVISION + 2, app?.relationshipRevision)
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_follow)
        assertNoSpinner(PROFILE_FOLLOW_ACTION_TAG)
        assertNull(app?.toast)
    }

    /** Failure while the sheet is closed uses app feedback and reopens on the confirmed action. */
    @Test fun failedWriteWhileClosedRestoresConfirmedActionAndPresentsFeedback() {
        val native = FollowReadRuntime(cachedFollowing = false)
        show(followed = FollowedPeople.of(emptyList(), SELF_HEX, ACCOUNT_REF, CURRENT_REVISION), native = native)
        settle()
        tapFollow()
        settle()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
        composeRule.runOnIdle { profileOpen.value = false }
        settle()
        native.failWrite()
        settle()
        assertEquals(AppText.Resource(R.string.profile_follow_failed), app?.toast?.title)
        assertEquals(CURRENT_REVISION, app?.relationshipRevision)

        composeRule.runOnIdle { profileOpen.value = true }
        settle()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_follow)
        assertEquals(listOf("followUser"), native.writes)
        assertNoSpinner(PROFILE_FOLLOW_ACTION_TAG)
    }

    /** A failure while the sheet is open restores the confirmed action and shows the notice over the sheet. */
    @Test fun failedWriteWhileOpenRestoresConfirmedActionAndShowsFeedback() {
        val native = FollowReadRuntime(cachedFollowing = false)
        show(followed = FollowedPeople.of(emptyList(), SELF_HEX, ACCOUNT_REF, CURRENT_REVISION), native = native)
        settle()
        tapFollow()
        settle()
        native.failWrite()
        settle()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_follow)
        assertNoSpinner(PROFILE_FOLLOW_ACTION_TAG)
        composeRule.onNodeWithText(context.getString(R.string.profile_follow_failed)).assertIsDisplayed()
    }

    /** Leaving the account after Follow then Unfollow still sends the Unfollow. */
    @Test fun lastChoiceIsStillSentAfterTheAccountIsLeft() {
        val native = FollowReadRuntime(cachedFollowing = false)
        show(followed = FollowedPeople.of(emptyList(), SELF_HEX, ACCOUNT_REF, CURRENT_REVISION), native = native)
        settle()
        tapFollow()
        settle()
        tapFollow()
        settle()
        composeRule.runOnIdle { checkNotNull(app).accountSession.handoff.beginRequest("bob") }

        native.finishWrite(listOf(TARGET_HEX))
        settle()
        assertEquals(listOf("followUser", "unfollowUser"), native.writes)
        native.failWrite()
        settle()
        assertNull(app?.toast)
    }

    /** A choice still waiting when its account signs out is dropped, although the runtime stays the same. */
    @Test fun waitingChoiceIsDroppedOnceTheAccountHasSignedOut() {
        val native = FollowReadRuntime(cachedFollowing = false)
        show(followed = FollowedPeople.of(emptyList(), SELF_HEX, ACCOUNT_REF, CURRENT_REVISION), native = native)
        settle()
        tapFollow()
        settle()
        tapFollow()
        settle()
        val follows = checkNotNull(app).profileFollows
        val held = follows.follow(ACCOUNT_REF, TARGET_HEX, seed = null)
        assertEquals(false, held.wanted)
        composeRule.runOnIdle { profileOpen.value = false }
        settle()
        completeSignOut()

        native.finishWrite(listOf(TARGET_HEX))
        settle()
        assertEquals(listOf("followUser"), native.writes)
        // The saved Follow stands, and nothing is left waiting for a later profile to pick up.
        assertNull(held.wanted)
        assertEquals(true, held.confirmed)
        assertNull(follows.follow(ACCOUNT_REF, TARGET_HEX, seed = null).following)
        assertEquals(CURRENT_REVISION + 1, app?.relationshipRevision)
        assertNull(app?.toast)
    }

    /** A wipe that leaves the choice's own account signed in, another account's or a failed one, only delays it. */
    @Test fun waitingChoiceIsSentOnceATeardownLeavesItsAccountSignedIn() {
        val native = holdFollowThenChooseUnfollow()
        composeRule.runOnIdle { checkNotNull(app).wipeInProgress = true }
        native.finishWrite(listOf(TARGET_HEX))
        settle()
        assertEquals(listOf("followUser"), native.writes)
        composeRule.runOnIdle { checkNotNull(app).wipeInProgress = false }
        settle()
        assertEquals(listOf("followUser", "unfollowUser"), native.writes)
        native.finishWrite(emptyList())
        settle()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_follow)
        assertEquals(CURRENT_REVISION + 2, app?.relationshipRevision)
        assertNull(app?.toast)
    }

    /** Wiping the account in view retires the runtime's generation, not the runtime a left account still writes on. */
    @Test fun waitingChoiceIsSentAfterTheAccountInViewIsWiped() {
        val native = holdFollowThenChooseUnfollow()
        composeRule.runOnIdle {
            val state = checkNotNull(app)
            state.accountSession.handoff.beginRequest("bob")
            WhiteNoiseAppState::class.java
                .getDeclaredMethod("setRuntimeGeneration", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .invoke(state, state.runtimeGeneration + 1)
        }

        native.finishWrite(listOf(TARGET_HEX))
        settle()
        assertEquals(listOf("followUser", "unfollowUser"), native.writes)
        assertNull(app?.toast)
    }

    /** A choice whose turn comes during its own account's sign-out waits for the end of it and is dropped. */
    @Test fun waitingChoiceIsDroppedWhenItsRunningSignOutFinishes() {
        val native = holdFollowThenChooseUnfollow()
        composeRule.runOnIdle { checkNotNull(app).signOutInProgress = true }
        native.cachedFollowing = true
        native.finishWrite(listOf(TARGET_HEX))
        settle()
        composeRule.runOnIdle {
            val state = checkNotNull(app)
            listAccounts(state, reconcileCachedAccountsAfterSignOut(state.accounts, ACCOUNT_REF))
            state.signOutInProgress = false
        }
        settle()
        assertEquals(listOf("followUser"), native.writes)
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
        assertNull(app?.toast)
    }

    /** Signing out keeps the account's copy, so signing in again before the first write returns keeps the choice. */
    @Test fun waitingChoiceIsSentAfterSigningOutAndBackIn() {
        val native = holdFollowThenChooseUnfollow()
        val signedIn = checkNotNull(app).accounts
        completeSignOut()
        composeRule.runOnIdle { listAccounts(checkNotNull(app), signedIn) }

        native.finishWrite(listOf(TARGET_HEX))
        settle()
        assertEquals(listOf("followUser", "unfollowUser"), native.writes)
        assertNull(app?.toast)
    }

    /** A wiped account that is signed in again is a new copy, which must not get the wiped copy's choice. */
    @Test fun waitingChoiceIsDroppedAfterAWipeAndSigningInAgain() {
        val native = holdFollowThenChooseUnfollow()
        wipeAndSignInAgain()

        native.cachedFollowing = true
        native.finishWrite(listOf(TARGET_HEX))
        settle()
        assertEquals(listOf("followUser"), native.writes)
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
        assertNull(app?.toast)
    }

    /** A choice made on the new copy is sent, although the first write began before the wipe. */
    @Test fun choiceMadeAfterAWipeAndSigningInAgainIsSent() {
        val native = FollowReadRuntime(cachedFollowing = false)
        show(followed = FollowedPeople.of(emptyList(), SELF_HEX, ACCOUNT_REF, CURRENT_REVISION), native = native)
        settle()
        tapFollow()
        settle()
        wipeAndSignInAgain()
        tapFollow()
        settle()

        native.finishWrite(listOf(TARGET_HEX))
        settle()
        assertEquals(listOf("followUser", "unfollowUser"), native.writes)
        assertNull(app?.toast)
    }

    /** A write that outlives its runtime neither hides nor reverses the choice made on the next runtime. */
    @Test fun aWriteFromAReplacedRuntimeLeavesTheNextChoiceAlone() {
        val replaced = FollowReadRuntime(cachedFollowing = false)
        show(followed = FollowedPeople.of(emptyList(), SELF_HEX, ACCOUNT_REF, CURRENT_REVISION), native = replaced)
        settle()
        tapFollow()
        settle()
        tapFollow()
        settle()
        val current = replaceRuntime()
        tapFollow()
        settle()
        assertEquals(listOf("followUser"), current.writes)

        replaced.finishWrite(listOf(TARGET_HEX))
        settle()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
        assertFollowIsSavedOnce(current)
        assertEquals(listOf("followUser"), replaced.writes)
    }

    /** A sheet reopened on the next runtime keeps its own choice when the replaced runtime's write fails. */
    @Test fun aWriteFromAReplacedRuntimeLeavesAReopenedSheetAlone() {
        val replaced = FollowReadRuntime(cachedFollowing = false)
        show(followed = FollowedPeople.of(emptyList(), SELF_HEX, ACCOUNT_REF, CURRENT_REVISION), native = replaced)
        settle()
        tapFollow()
        settle()
        composeRule.runOnIdle { profileOpen.value = false }
        settle()
        val current = replaceRuntime()
        composeRule.runOnIdle { profileOpen.value = true }
        settle()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_follow)
        tapFollow()
        settle()

        replaced.failWrite()
        settle()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
        assertFollowIsSavedOnce(current)
    }

    /** An unread follow list leaves the contact unknown, so no NIP-05 lookup is offered before it answers (#4803). */
    @Test fun unreadFollowListLeavesTheContactUnknownUntilTheReadAnswers() {
        val runtime = FollowReadRuntime(cachedFollowing = false)
        val contacts = mutableListOf<Boolean?>()
        val followed = FollowedPeople.of(listOf(TARGET_HEX), SELF_HEX, "bob", CURRENT_REVISION)
        show(followed = followed, native = runtime) { state ->
            val owner = remember { PersonProfileOwner { true } }
            contacts += rememberProfileFollowAction(state, owner, TARGET_HEX, creatingChat = false) {}.contact
        }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(listOf<Boolean?>(null), contacts.distinct())
        settle()
        assertEquals(false, contacts.last())
    }

    /** A blocked person's sheet offers Unblock, enabled, on its first frame. */
    @Test fun blockedPersonOpensOnUnblock() {
        show(followed = FollowedPeople.None, blocked = true)
        assertRow(PROFILE_BLOCK_ACTION_TAG, R.string.profile_unblock)
        assertNoSpinner(PROFILE_BLOCK_ACTION_TAG)
        settle()
        assertRow(PROFILE_BLOCK_ACTION_TAG, R.string.profile_unblock)
    }

    /** A mirrored list that does not hold the person offers Block, enabled, on its first frame. */
    @Test fun unblockedPersonOpensOnEnabledBlock() {
        show(followed = FollowedPeople.None, blocked = false)
        assertRow(PROFILE_BLOCK_ACTION_TAG, R.string.profile_block)
    }

    /**
     * When the profile reference starts cold (not yet in the entity cache), settling the off-main
     * decode immediately seeds Follow and Block from cached mirrors while the follow confirmation
     * read is still held open.
     */
    @Test fun coldReferenceInitializesRelationshipFromCachedMirrorsWhenHexSettles() {
        val runtime = FollowReadRuntime()
        val followed = FollowedPeople.of(listOf(TARGET_HEX), SELF_HEX, ACCOUNT_REF, CURRENT_REVISION)
        show(followed = followed, blocked = true, native = runtime, seedIdentity = false)
        composeRule.mainClock.advanceTimeByFrame()
        shadowOf(Looper.getMainLooper()).idle()
        // Run the off-main entity decode turn so hex resolves while the follow confirmation read is still queued.
        io.runOne()
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.mainClock.advanceTimeByFrame()
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.mainClock.advanceTimeByFrame()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
        assertNoSpinner(PROFILE_FOLLOW_ACTION_TAG)
        assertRow(PROFILE_BLOCK_ACTION_TAG, R.string.profile_unblock)
        settle()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
    }

    /** Asserts the row tagged [rowTag] reads [label] and is [enabled]. */
    private fun assertRow(
        rowTag: String,
        label: Int,
        enabled: Boolean = true,
    ) {
        val inRow = hasTestTag(rowTag) or hasAnyAncestor(hasTestTag(rowTag))
        composeRule.onNode(inRow and hasText(context.getString(label)), useUnmergedTree = true).assertExists()
        val action = composeRule.onNode(inRow and hasClickAction(), useUnmergedTree = true)
        if (enabled) action.assertIsEnabled() else action.assertIsNotEnabled()
    }

    /** Completes the Follow held by [native] and checks that it was the only write and that it holds. */
    private fun assertFollowIsSavedOnce(native: FollowReadRuntime) {
        native.cachedFollowing = true
        native.finishWrite(listOf(TARGET_HEX))
        settle()
        assertEquals(listOf("followUser"), native.writes)
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
        assertNoSpinner(PROFILE_FOLLOW_ACTION_TAG)
        assertEquals(CURRENT_REVISION + 1, app?.relationshipRevision)
        assertNull(app?.toast)
    }

    /** Replaces the app's runtime while a write may still be out on the previous one. */
    private fun replaceRuntime(): FollowReadRuntime {
        val next = FollowReadRuntime(cachedFollowing = false)
        composeRule.runOnIdle {
            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .set(app, AppMarmotRuntime("profile-follow-next-runtime", next.marmot))
        }
        return next
    }

    /** Marks the account signed out as a finished sign-out does: no progress flag stays up and the runtime is kept. */
    private fun completeSignOut() {
        composeRule.runOnIdle {
            val state = checkNotNull(app)
            listAccounts(state, reconcileCachedAccountsAfterSignOut(state.accounts, ACCOUNT_REF))
            check(!state.signOutInProgress && !state.wipeInProgress)
        }
    }

    /** Replaces the accounts [state] lists, as an account refresh does. */
    private fun listAccounts(
        state: WhiteNoiseAppState,
        accounts: List<AccountSummaryFfi>,
    ) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setAccounts", List::class.java)
            .apply { isAccessible = true }
            .invoke(state, accounts)
    }

    /** Removes the account's copy as a finished wipe does, and then lists the account as signed in again. */
    private fun wipeAndSignInAgain() {
        composeRule.runOnIdle {
            val state = checkNotNull(app)
            val signedIn = state.accounts
            listAccounts(state, signedIn.filterNot { it.label == ACCOUNT_REF })
            state.retireDeviceUnlinkedNotice(ACCOUNT_REF)
            listAccounts(state, signedIn)
        }
        settle()
    }

    /** Opens the profile, holds its Follow and leaves an Unfollow waiting behind it. */
    private fun holdFollowThenChooseUnfollow(): FollowReadRuntime {
        val native = FollowReadRuntime(cachedFollowing = false)
        show(followed = FollowedPeople.of(emptyList(), SELF_HEX, ACCOUNT_REF, CURRENT_REVISION), native = native)
        settle()
        repeat(2) {
            tapFollow()
            settle()
        }
        assertEquals(listOf("followUser"), native.writes)
        return native
    }

    /** Taps the Follow row. */
    private fun tapFollow() {
        val inRow = hasTestTag(PROFILE_FOLLOW_ACTION_TAG) or hasAnyAncestor(hasTestTag(PROFILE_FOLLOW_ACTION_TAG))
        composeRule.onNode(inRow and hasClickAction(), useUnmergedTree = true).performClick()
    }

    private fun assertNoSpinner(rowTag: String) {
        composeRule
            .onAllNodes(
                hasAnyAncestor(hasTestTag(rowTag)) and hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate),
                useUnmergedTree = true,
            ).fetchSemanticsNodes()
            .let { check(it.isEmpty()) { "$rowTag shows a spinner on its first frame" } }
    }

    /** Lets the background confirmation and every later frame run. */
    private fun settle() {
        composeRule.mainClock.autoAdvance = true
        do {
            io.runAll()
            composeRule.waitForIdle()
        } while (io.hasPending)
    }

    /**
     * Composes the sheet with frames held, so assertions read the first composed frame before any effect's result can
     * recompose it. [blocked] binds the active account's block-list mirror first; null leaves it unbound. [native]
     * installs a runtime whose follow read can be held open. [probe] replaces the sheet with a smaller composable.
     */
    private fun show(
        followed: FollowedPeople,
        blocked: Boolean? = null,
        native: FollowReadRuntime? = null,
        seedIdentity: Boolean = true,
        probe: (@Composable (WhiteNoiseAppState) -> Unit)? = null,
    ) {
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { TARGET_HEX },
                accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, SELF_HEX)),
                activeAccountRef = ACCOUNT_REF,
                initialMarmotRuntime = native?.let { AppMarmotRuntime("profile-follow-read-test", it.marmot) },
                marmotIoDispatcher = io,
            )
        app = state
        if (seedIdentity) {
            state.profiles.nostrEntityAccountIds.put(PUBLIC_KEY, TARGET_HEX, rememberMisses = false)
        }
        if (blocked != null) {
            val blockedUser = BlockedUserFfi(TARGET_HEX, isPrivate = false, createdAtMs = 1L)
            val users = listOfNotNull(blockedUser.takeIf { blocked })
            val snapshot = BlockListSnapshotFfi(1uL, users)
            // Binding names the account at once; installing the snapshot directly avoids waiting on the stream.
            state.runtimeMirrors.blocks.bind(ACCOUNT_REF) { MirroredBlockList(snapshot) }
            state.runtimeMirrors.blocks.install(snapshot)
        }
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            CompositionLocalProvider(LocalFollowedPeople provides followed) {
                WhiteNoiseTheme {
                    if (probe != null) {
                        probe(state)
                    } else if (profileOpen.value) {
                        ProfileSheet(
                            appState = state,
                            npub = PUBLIC_KEY,
                            onOpenGroup = { _, _ -> },
                            onStartGroup = {},
                            onDismiss = {},
                        )
                    }
                }
            }
        }
    }

    /** One snapshot and then the end of the stream, as a list that does not change during the test. */
    private class MirroredBlockList(
        private val initial: BlockListSnapshotFfi,
    ) : BlockListSubscriptionInterface {
        override fun snapshot(): BlockListSnapshotFfi = initial

        override suspend fun next(): BlockListSnapshotFfi? = null
    }

    /**
     * Runs the binding's IO turns on the test thread only when asked, so a read can stay out across frames without a
     * worker thread.
     */
    private class QueuedIo : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()
        val hasPending get() = tasks.isNotEmpty()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            tasks.add(block)
        }

        /** Runs the next queued IO task, leaving later tasks pending across frames. */
        fun runOne() {
            if (tasks.isNotEmpty()) tasks.removeFirst().run()
        }

        fun runAll() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }

    /** Reads a controllable local value and holds each exact native write until the test supplies its outcome. */
    private class FollowReadRuntime(
        var cachedFollowing: Boolean = true,
        private val failRead: Boolean = false,
    ) {
        var readEntered = false
            private set
        val writes = mutableListOf<String>()
        private var pending: Continuation<List<String>>? = null

        /** Completes the held write with the account's new follow list. */
        fun finishWrite(follows: List<String>) = takeWrite().resumeWith(Result.success(follows))

        /** Rejects the held write. */
        fun failWrite() = takeWrite().resumeWithException(IllegalStateException("Publish rejected"))

        /** Hands over the held write once. */
        private fun takeWrite(): Continuation<List<String>> = checkNotNull(pending).also { pending = null }

        val marmot: MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name.substringBefore('-')) {
                    "isFollowing" -> {
                        readEntered = true
                        check(!failRead) { "Follow read failed" }
                        cachedFollowing
                    }
                    "followUser", "unfollowUser" -> {
                        check(pending == null)
                        val arguments = checkNotNull(args)
                        check(arguments[0] == ACCOUNT_REF && arguments[1] == TARGET_HEX)
                        @Suppress("UNCHECKED_CAST")
                        val completion = arguments.last() as Continuation<List<String>>
                        pending = completion
                        writes += method.name.substringBefore('-')
                        COROUTINE_SUSPENDED
                    }
                    "isUserBlocked", "moderationReportingAvailable" -> false
                    "recordHostTiming", "recordHostPerformance" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "toString" -> "FollowReadRuntime"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> throw IllegalArgumentException("Marmot is not initialized")
                }
            } as MarmotInterface
    }

    private companion object {
        const val ACCOUNT_REF = "alice"

        /** A fresh app state's relationship revision: no follow change has been made. */
        const val CURRENT_REVISION = 0L
        const val STALE_REVISION = CURRENT_REVISION - 1
        const val PUBLIC_KEY = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
        val SELF_HEX = "11".repeat(32)
        val TARGET_HEX = "aa".repeat(32)
    }
}
