package dev.ipf.whitenoise.android.ui.profile

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockListSubscriptionInterface
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The profile sheet's Follow and Block rows open on the answer the app already holds in memory: the active account's
 * follow list and the live block-list mirror. The first composed frame shows the settled label, enabled, without a
 * spinner; the binding read only confirms it in the background.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ProfileSheetRelationshipFirstFrameTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var app: WhiteNoiseAppState? = null

    @After
    fun stopMirror() {
        app?.runtimeMirrors?.blocks?.stop()
    }

    /** A followed person's sheet offers Remove Contact, enabled and without a spinner, on its first frame. */
    @Test
    fun followedPersonOpensOnRemoveContact() {
        show(followed = FollowedPeople.of(listOf(TARGET_HEX), SELF_HEX, ACCOUNT_REF))

        followRow().assertTextContains(context.getString(R.string.profile_unfollow)).assertIsEnabled()
        assertNoSpinner(PROFILE_FOLLOW_ACTION_TAG)
        // The next frame runs the confirmation effect; a seeded row must not turn into a spinner while it reads.
        composeRule.mainClock.advanceTimeByFrame()
        followRow().assertTextContains(context.getString(R.string.profile_unfollow)).assertIsEnabled()
        assertNoSpinner(PROFILE_FOLLOW_ACTION_TAG)
        settle()
        followRow().assertTextContains(context.getString(R.string.profile_unfollow)).assertIsEnabled()
    }

    /** A read list that does not hold the person answers "not followed" at once, so Add Contact is usable. */
    @Test
    fun unfollowedPersonOpensOnEnabledAddContact() {
        show(followed = FollowedPeople.of(emptyList(), SELF_HEX, ACCOUNT_REF))

        followRow().assertTextContains(context.getString(R.string.profile_follow)).assertIsEnabled()
        assertNoSpinner(PROFILE_FOLLOW_ACTION_TAG)
    }

    /** Another account's list must not answer for the active one: the row waits for the binding read instead. */
    @Test
    fun anotherAccountsFollowListDoesNotSeedTheRow() {
        show(followed = FollowedPeople.of(listOf(TARGET_HEX), SELF_HEX, accountRef = "bob"))

        followRow().assertTextContains(context.getString(R.string.profile_follow)).assertIsNotEnabled()
    }

    /** A blocked person's sheet offers Unblock, enabled, on its first frame. */
    @Test
    fun blockedPersonOpensOnUnblock() {
        show(followed = FollowedPeople.None, blocked = true)

        blockRow().assertTextContains(context.getString(R.string.profile_unblock)).assertIsEnabled()
        assertNoSpinner(PROFILE_BLOCK_ACTION_TAG)
        settle()
        blockRow().assertTextContains(context.getString(R.string.profile_unblock)).assertIsEnabled()
    }

    /** A mirrored list that does not hold the person offers Block, enabled, on its first frame. */
    @Test
    fun unblockedPersonOpensOnEnabledBlock() {
        show(followed = FollowedPeople.None, blocked = false)

        blockRow().assertTextContains(context.getString(R.string.profile_block)).assertIsEnabled()
    }

    private fun followRow(): SemanticsNodeInteraction = composeRule.onNodeWithTag(PROFILE_FOLLOW_ACTION_TAG)

    private fun blockRow(): SemanticsNodeInteraction = composeRule.onNodeWithTag(PROFILE_BLOCK_ACTION_TAG)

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
        composeRule.waitForIdle()
    }

    /**
     * Composes the sheet with frames held, so assertions read the first composed frame before any effect's result can
     * recompose it. [blocked] binds the active account's block-list mirror first; null leaves it unbound.
     */
    private fun show(
        followed: FollowedPeople,
        blocked: Boolean? = null,
    ) {
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(EmptyDraftPersistence),
                accountIdHexResolver = { TARGET_HEX },
                accounts = listOf(AccountSummaryFfi(ACCOUNT_REF, SELF_HEX, true, false, false, true, false)),
                activeAccountRef = ACCOUNT_REF,
            )
        app = state
        if (blocked != null) {
            val blockedUser = BlockedUserFfi(TARGET_HEX, isPrivate = false, createdAtMs = 1L)
            val users = listOfNotNull(blockedUser.takeIf { blocked })
            state.runtimeMirrors.blocks.bind(ACCOUNT_REF) { MirroredBlockList(BlockListSnapshotFfi(1uL, users)) }
            composeRule.waitUntil(MIRROR_TIMEOUT_MILLIS) { state.runtimeMirrors.blocks.revision == 1uL }
        }
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            CompositionLocalProvider(LocalFollowedPeople provides followed) {
                WhiteNoiseTheme {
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

    /** One snapshot and then the end of the stream, as a list that does not change during the test. */
    private class MirroredBlockList(
        private val initial: BlockListSnapshotFfi,
    ) : BlockListSubscriptionInterface {
        override fun snapshot(): BlockListSnapshotFfi = initial

        override suspend fun next(): BlockListSnapshotFfi? = null
    }

    private object EmptyDraftPersistence : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    private companion object {
        const val ACCOUNT_REF = "alice"
        const val PUBLIC_KEY = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
        const val MIRROR_TIMEOUT_MILLIS = 5_000L
        val SELF_HEX = "11".repeat(32)
        val TARGET_HEX = "aa".repeat(32)
    }
}
