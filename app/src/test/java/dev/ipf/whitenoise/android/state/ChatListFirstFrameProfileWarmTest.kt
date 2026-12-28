package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatListFirstFrameProfileWarmTest {
    @Test
    fun persistedProfileSkipsRedundantDisplayNameReadWhileProfileMissKeepsFallback() =
        runTest {
            val profileBackedDisplayNameReads = AtomicInteger(0)
            val fallbackDisplayNameReads = AtomicInteger(0)
            val appState =
                appState(
                    profileReader = { id -> peerProfile().takeIf { id == PEER_ID } },
                    profileDisplayNameReader = { id ->
                        if (id == PEER_ID) {
                            profileBackedDisplayNameReads.incrementAndGet()
                            "ignored-profile-name"
                        } else {
                            fallbackDisplayNameReads.incrementAndGet()
                            FALLBACK_PEER_NAME
                        }
                    },
                    profileRefreshRequest = {},
                )
            appState.warmProfilePresentationsBlocking(listOf(PEER_ID, FALLBACK_PEER_ID))
            assertEquals(0, profileBackedDisplayNameReads.get())
            assertEquals(1, fallbackDisplayNameReads.get())
            assertEquals(PEER_NAME, appState.chatMemberTitleCached(PEER_ID))
            assertEquals(FALLBACK_PEER_NAME, appState.chatMemberTitleCached(FALLBACK_PEER_ID))
        }

    @Test
    fun cachedDmProfileIsMaterializedBeforeTheWarmBoundaryCompletes() =
        runTest {
            val readStarted = CompletableDeferred<Unit>()
            val releaseRead = CompletableDeferred<Unit>()
            var relayRefreshRequests = 0
            val appState =
                appState(
                    profileReader = {
                        readStarted.complete(Unit)
                        releaseRead.await()
                        peerProfile()
                    },
                    profileDisplayNameReader = { PEER_NAME },
                    profileRefreshRequest = { relayRefreshRequests += 1 },
                )
            val warm = async { appState.warmProfilePresentationsBlocking(listOf(PEER_ID)) }
            readStarted.await()
            assertFalse("the first-frame boundary must await the local profile read", warm.isCompleted)
            releaseRead.complete(Unit)
            warm.await()
            assertEquals(PEER_NAME, appState.chatMemberTitleCached(PEER_ID))
            assertEquals(PEER_AVATAR, appState.avatarUrl(PEER_ID))
            assertEquals("local materialization must not start relay refresh", 0, relayRefreshRequests)
        }

    /** A blocking warm joins the lazy read already in flight instead of reading the profile twice. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun blockingWarmSharesAnAlreadyRunningLazyMaterialization() =
        runTest {
            // The lazy owner publishes back to Main after off-thread identity encoding.
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val releaseRead = CompletableDeferred<Unit>()
            val readStarted = CompletableDeferred<Unit>()
            var profileReads = 0
            var displayNameReads = 0
            val appState =
                appState(
                    profileReader = {
                        profileReads += 1
                        readStarted.complete(Unit)
                        releaseRead.await()
                        peerProfile()
                    },
                    profileDisplayNameReader = {
                        displayNameReads += 1
                        PEER_NAME
                    },
                    profileRefreshRequest = { error("relay unavailable") },
                )
            try {
                appState.requestProfile(PEER_ID)
                readStarted.await()
                val warm = async { appState.warmProfilePresentationsBlocking(listOf(PEER_ID)) }
                runCurrent()
                assertFalse("the warm must await the shared local read", warm.isCompleted)
                assertEquals("the lazy and blocking paths must not duplicate userProfile", 1, profileReads)
                releaseRead.complete(Unit)
                warm.await()
                assertEquals(1, profileReads)
                assertEquals("a persisted profile must not trigger a redundant displayName read", 0, displayNameReads)
                assertEquals(PEER_NAME, appState.chatMemberTitleCached(PEER_ID))
            } finally {
                releaseRead.complete(Unit)
                joinScopesAndResetMain(appState)
            }
        }

    /** A picker's avatar refresh queued under the previous account never reaches relay work. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aQueuedOldSuggestionCannotRefreshAfterSwitchingAccounts() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val occupied = (1..6).map { "%064x".format(it) }
            val release = CompletableDeferred<Unit>()
            val requested = mutableListOf<String>()
            val nextAccount = StateRecords.accountSummary(label = "next", accountIdHex = "44".repeat(32))
            val state =
                appState(
                    profileReader = { peerProfile().copy(picture = null) },
                    profileDisplayNameReader = { PEER_NAME },
                    profileRefreshRequest = { id ->
                        requested += id
                        if (id in occupied) release.await()
                    },
                    accounts = listOf(activeAccount(), nextAccount),
                )
            try {
                state.warmProfilePresentationsBlocking(occupied + PEER_ID + FALLBACK_PEER_ID)
                state.requestProfiles(occupied)
                runCurrent()
                assertEquals(occupied.toSet(), requested.toSet())
                val owner = state.profileScope.coroutineContext.job
                val occupiedJobs = owner.children.toSet()
                state.contactAvatarSource(PEER_ID)
                runCurrent()
                val queued = (owner.children.toSet() - occupiedJobs).single()
                assertFalse(PEER_ID in requested)

                state.replaceActiveAccountForTest(nextAccount.label)
                release.complete(Unit)
                state.requestProfile(FALLBACK_PEER_ID)
                (owner.children.toList() + queued).joinAll()

                assertEquals(occupied.toSet() + FALLBACK_PEER_ID, requested.toSet())
            } finally {
                release.complete(Unit)
                joinScopesAndResetMain(state)
            }
        }

    private fun appState(
        profileReader: suspend (String) -> UserProfileMetadataFfi?,
        profileDisplayNameReader: suspend (String) -> String?,
        profileRefreshRequest: suspend (String) -> Unit,
        accounts: List<AccountSummaryFfi> = listOf(activeAccount()),
    ): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts = accounts,
            activeAccountRef = ACCOUNT_REF,
            profileReader = profileReader,
            profileDisplayNameReader = profileDisplayNameReader,
            profileRefreshRequest = profileRefreshRequest,
        )
    }

    /** Builds the running local-signing active account summary. */
    private fun activeAccount() = StateRecords.accountSummary(label = ACCOUNT_REF, accountIdHex = ACCOUNT_ID)

    private fun peerProfile() =
        UserProfileMetadataFfi(
            name = "alice",
            displayName = PEER_NAME,
            about = null,
            picture = PEER_AVATAR,
            nip05 = null,
            lud16 = null,
        )

    private companion object {
        const val ACCOUNT_REF = "primary"
        val ACCOUNT_ID = "11".repeat(32)
        val PEER_ID = "22".repeat(32)
        val FALLBACK_PEER_ID = "33".repeat(32)
        const val PEER_NAME = "Alice"
        const val FALLBACK_PEER_NAME = "Bob"
        const val PEER_AVATAR = "https://profiles.example/alice.jpg"
    }
}
