package dev.ipf.whitenoise.android.ui.profile

import android.content.Context
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockListSubscriptionInterface
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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

    private var native: HeldFollowRead? = null

    @After
    fun stopMirror() {
        app?.runtimeMirrors?.blocks?.stop()
        native?.stop()
    }

    /** A followed person's sheet offers Remove contact, enabled and without a spinner, on its first frame. */
    @Test
    fun followedPersonOpensOnRemoveContact() {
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
    @Test
    fun followedPersonKeepsRemoveContactWhileTheReadIsOut() {
        val held = HeldFollowRead().also { native = it }
        show(followed = FollowedPeople.of(listOf(TARGET_HEX), SELF_HEX, ACCOUNT_REF, CURRENT_REVISION), native = held)

        composeRule.mainClock.advanceTimeByFrame()
        idleMainUntil { held.readEntered }
        // Draw a frame with the read out, so a loading state set when it started would show here.
        composeRule.mainClock.advanceTimeByFrame()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
        assertNoSpinner(PROFILE_FOLLOW_ACTION_TAG)
        held.release()
        settle()
        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_unfollow)
    }

    /** A read list that does not hold the person answers "not followed" at once, so Add contact is usable. */
    @Test
    fun unfollowedPersonOpensOnEnabledAddContact() {
        show(followed = FollowedPeople.of(emptyList(), SELF_HEX, ACCOUNT_REF, CURRENT_REVISION))

        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_follow)
        assertNoSpinner(PROFILE_FOLLOW_ACTION_TAG)
    }

    /** Another account's list must not answer for the active one: the row waits for the binding read instead. */
    @Test
    fun anotherAccountsFollowListDoesNotSeedTheRow() {
        show(followed = FollowedPeople.of(listOf(TARGET_HEX), SELF_HEX, "bob", CURRENT_REVISION))

        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_follow, enabled = false)
    }

    /**
     * A list read under another relationship revision, such as one read before a follow change whose refresh is still
     * out, must not offer the action that change replaced: the row waits for the binding read instead.
     */
    @Test
    fun followListFromAnotherRelationshipRevisionDoesNotSeedTheRow() {
        show(followed = FollowedPeople.of(emptyList(), SELF_HEX, ACCOUNT_REF, STALE_REVISION))

        assertRow(PROFILE_FOLLOW_ACTION_TAG, R.string.profile_follow, enabled = false)
    }

    /** A blocked person's sheet offers Unblock, enabled, on its first frame. */
    @Test
    fun blockedPersonOpensOnUnblock() {
        show(followed = FollowedPeople.None, blocked = true)

        assertRow(PROFILE_BLOCK_ACTION_TAG, R.string.profile_unblock)
        assertNoSpinner(PROFILE_BLOCK_ACTION_TAG)
        settle()
        assertRow(PROFILE_BLOCK_ACTION_TAG, R.string.profile_unblock)
    }

    /** A mirrored list that does not hold the person offers Block, enabled, on its first frame. */
    @Test
    fun unblockedPersonOpensOnEnabledBlock() {
        show(followed = FollowedPeople.None, blocked = false)

        assertRow(PROFILE_BLOCK_ACTION_TAG, R.string.profile_block)
    }

    /**
     * Asserts the row tagged [rowTag] reads [label] and is [enabled]. The unmerged tree is read because the sheet's
     * first frame merges the rows into an ancestor that the settled sheet does not.
     */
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

    private fun assertNoSpinner(rowTag: String) {
        composeRule
            .onAllNodes(
                hasAnyAncestor(hasTestTag(rowTag)) and hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate),
                useUnmergedTree = true,
            ).fetchSemanticsNodes()
            .let { check(it.isEmpty()) { "$rowTag shows a spinner on its first frame" } }
    }

    /** Runs main-looper work, but no frame, until [condition] holds. */
    private fun idleMainUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(MIRROR_TIMEOUT_MILLIS)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Condition not reached" }
            Thread.sleep(IDLE_POLL_MILLIS)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    /** Lets the background confirmation and every later frame run. */
    private fun settle() {
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
    }

    /**
     * Composes the sheet with frames held, so assertions read the first composed frame before any effect's result can
     * recompose it. [blocked] binds the active account's block-list mirror first; null leaves it unbound. [native]
     * installs a runtime whose follow read can be held open.
     */
    private fun show(
        followed: FollowedPeople,
        blocked: Boolean? = null,
        native: HeldFollowRead? = null,
    ) {
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(EmptyDraftPersistence),
                accountIdHexResolver = { TARGET_HEX },
                accounts = listOf(AccountSummaryFfi(ACCOUNT_REF, SELF_HEX, true, false, false, true, false)),
                activeAccountRef = ACCOUNT_REF,
                initialMarmotRuntime = native?.let { AppMarmotRuntime("profile-follow-read-test", it.marmot) },
                marmotIoDispatcher = native?.dispatcher ?: Dispatchers.IO,
            )
        app = state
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

    /** A runtime whose follow read stays inside the binding until [release]; any other call fails as if unstarted. */
    private class HeldFollowRead {
        private val pool = Executors.newCachedThreadPool()
        private val released = CountDownLatch(1)

        @Volatile var readEntered = false
            private set

        val dispatcher = pool.asCoroutineDispatcher()

        val marmot: MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name.substringBefore('-')) {
                    "isFollowing" -> {
                        readEntered = true
                        check(released.await(MIRROR_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) { "Read held too long" }
                        true
                    }
                    "isUserBlocked", "moderationReportingAvailable" -> false
                    "recordHostTiming", "recordHostPerformance" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "toString" -> "HeldFollowRead"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> throw IllegalArgumentException("Marmot is not initialized")
                }
            } as MarmotInterface

        fun release() = released.countDown()

        fun stop() {
            released.countDown()
            dispatcher.close()
        }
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

        /** A fresh app state's relationship revision: no follow change has been made. */
        const val CURRENT_REVISION = 0L
        const val STALE_REVISION = CURRENT_REVISION - 1
        const val PUBLIC_KEY = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
        const val MIRROR_TIMEOUT_MILLIS = 5_000L
        const val IDLE_POLL_MILLIS = 5L
        val SELF_HEX = "11".repeat(32)
        val TARGET_HEX = "aa".repeat(32)
    }
}
