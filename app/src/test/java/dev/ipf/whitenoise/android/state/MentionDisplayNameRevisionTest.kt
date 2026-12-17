package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.UserProfileMetadataFfi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MentionDisplayNameRevisionTest {
    private val dispatcher = StandardTestDispatcher()
    private val resolverCalls = AtomicInteger(0)
    private val refreshRequests = AtomicInteger(0)
    private var fixture: WhiteNoiseAppState? = null

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    /** Keep Main installed until fixture-owned profile reads and notification refreshes have stopped. */
    @After
    fun tearDown() {
        try {
            runTest(dispatcher) {
                val state = fixture ?: return@runTest
                val jobs =
                    listOf(state.profileScope, state.notificationScope, state.mutationsScope)
                        .map { it.coroutineContext.job }
                jobs.forEach { it.cancel() }
                jobs.joinAll()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun mentionConvertsOncePerStringAndDefersTheProfileFetchOffComposition() =
        runTest(dispatcher) {
            val appState = appState()
            repeat(20) { assertNull(appState.mentionDisplayName(MENTION)) }
            assertEquals("bech32 to hex must not cross the resolver synchronously on Main", 0, resolverCalls.get())
            assertEquals("a miss must not start a fetch while composing", 0, refreshRequests.get())
            runCurrent()
            assertEquals("bech32 to hex must coalesce across recompositions", 1, resolverCalls.get())
            assertEquals("warming the entity id must not start a relay fetch inline", 0, refreshRequests.get())
            repeat(20) { assertNull(appState.mentionDisplayName(MENTION)) }
            assertEquals("warmed bech32 to hex must be memoized across recompositions", 1, resolverCalls.get())
            assertEquals("a miss must not start a fetch while composing", 0, refreshRequests.get())
            runCurrent()
        }

    @Test
    fun mentionInvalidatesOnlyForItsOwnProfileAndNameArrivesWithIt() =
        runTest(dispatcher) {
            val appState = appState()
            appState.warmNostrEntityAccountIdsBlocking(listOf(MENTION))
            val invalidations = AtomicInteger(0)
            val observer = SnapshotStateObserver { it() }
            observer.start()
            try {
                observer.observeReads(Unit, { invalidations.incrementAndGet() }) {
                    appState.mentionDisplayName(MENTION)
                }
                appState.profiles.revisions.bumpGlobal()
                appState.profiles.revisions.bumpAccount(OTHER_ID)
                Snapshot.sendApplyNotifications()
                assertEquals(
                    "global and unrelated account revisions must not invalidate the mention",
                    0,
                    invalidations.get(),
                )
                val before = appState.profileAccountRevisionForCompose(PEER_ID)
                appState.profiles.revisions.bumpAccount(OTHER_ID)
                assertEquals(
                    "another account's bump must not change this account's revision",
                    before,
                    appState.profileAccountRevisionForCompose(PEER_ID),
                )
                appState.warmProfilePresentationsBlocking(listOf(PEER_ID))
                Snapshot.sendApplyNotifications()
                assertTrue("the referenced profile arriving must invalidate it", invalidations.get() >= 1)
                assertEquals(PEER_NAME, appState.mentionDisplayName(MENTION))
            } finally {
                observer.stop()
            }
        }

    @Test
    fun chatMemberNameCachedInvalidatesOnlyForItsOwnProfile() =
        runTest(dispatcher) {
            val appState = appState()
            val invalidations = AtomicInteger(0)
            val observer = SnapshotStateObserver { it() }
            observer.start()
            try {
                observer.observeReads(Unit, { invalidations.incrementAndGet() }) {
                    appState.profiles.chatMemberNameCached(PEER_ID)
                }
                appState.profiles.revisions.bumpGlobal()
                appState.profiles.revisions.bumpAccount(OTHER_ID)
                Snapshot.sendApplyNotifications()
                assertEquals("unrelated profile updates must not invalidate this member", 0, invalidations.get())
                appState.warmProfilePresentationsBlocking(listOf(PEER_ID))
                Snapshot.sendApplyNotifications()
                assertTrue("the member's profile arriving must invalidate it", invalidations.get() >= 1)
                assertEquals(PEER_NAME, appState.profiles.chatMemberNameCached(PEER_ID))
                assertEquals(PEER_NAME, appState.contactDisplayNameCachedOrNull(ACCOUNT_REF, PEER_ID))

                val beforeReset = invalidations.get()
                observer.observeReads(Unit, { invalidations.incrementAndGet() }) {
                    appState.profiles.chatMemberNameCached(PEER_ID)
                }
                appState.profiles.revisions.resetAccounts()
                Snapshot.sendApplyNotifications()
                assertTrue("epoch reset must invalidate per-account cached reads", invalidations.get() > beforeReset)
            } finally {
                observer.stop()
            }
        }

    @Test
    fun mentionPrefersPrivateNicknameWithoutKind0ProfileAndUpdatesOnRenameAndClear() =
        runTest(dispatcher) {
            val appState = appState(profileReader = { null })
            appState.warmNostrEntityAccountIdsBlocking(listOf(MENTION))
            val invalidations = AtomicInteger(0)
            val observer = SnapshotStateObserver { it() }
            observer.start()
            try {
                observer.observeReads(Unit, { invalidations.incrementAndGet() }) {
                    assertNull(appState.mentionDisplayName(MENTION))
                }
                assertEquals(appState.unknownMentionSpeech, appState.mentionSpeechName(MENTION))

                appState.setContactNickname(OTHER_ID, "Unrelated")
                Snapshot.sendApplyNotifications()
                assertEquals("unrelated contact nickname must not invalidate this mention", 0, invalidations.get())

                appState.setContactNickname(PEER_ID, "Build agent")
                Snapshot.sendApplyNotifications()
                assertTrue("saving the contact nickname must invalidate the mention", invalidations.get() >= 1)
                assertEquals("Build agent", appState.mentionDisplayName(MENTION))
                assertEquals("Build agent", appState.mentionSpeechName(MENTION))

                val beforeRename = invalidations.get()
                observer.observeReads(Unit, { invalidations.incrementAndGet() }) {
                    assertEquals("Build agent", appState.mentionDisplayName(MENTION))
                }
                appState.setContactNickname(PEER_ID, "CI bot")
                Snapshot.sendApplyNotifications()
                assertTrue(
                    "renaming the contact nickname must invalidate the mention",
                    invalidations.get() > beforeRename,
                )
                assertEquals("CI bot", appState.mentionDisplayName(MENTION))

                appState.setContactNickname(PEER_ID, "")
                Snapshot.sendApplyNotifications()
                assertNull(appState.mentionDisplayName(MENTION))
                assertEquals(appState.unknownMentionSpeech, appState.mentionSpeechName(MENTION))
            } finally {
                observer.stop()
                appState.setContactNickname(PEER_ID, "")
                appState.setContactNickname(OTHER_ID, "")
            }
        }

    @Test
    fun mentionKeepsPrivateNicknameOverLatePublicMetadataUntilCleared() =
        runTest(dispatcher) {
            val appState = appState()
            appState.warmNostrEntityAccountIdsBlocking(listOf(MENTION))
            try {
                appState.setContactNickname(PEER_ID, "Build agent")
                assertEquals("Build agent", appState.mentionDisplayName(MENTION))
                appState.warmProfilePresentationsBlocking(listOf(PEER_ID))
                Snapshot.sendApplyNotifications()
                assertEquals(
                    "private nickname must stay ahead of late public metadata",
                    "Build agent",
                    appState.mentionDisplayName(MENTION),
                )
                appState.setContactNickname(PEER_ID, "")
                Snapshot.sendApplyNotifications()
                assertEquals(
                    "clearing the nickname must reveal the public profile name",
                    PEER_NAME,
                    appState.mentionDisplayName(MENTION),
                )
            } finally {
                appState.setContactNickname(PEER_ID, "")
            }
        }

    @Test
    fun mentionPrivateNicknameIsScopedToViewingAccount() =
        runTest(dispatcher) {
            val appState = appState(accounts = listOf(activeAccount(), secondAccount()))
            appState.warmNostrEntityAccountIdsBlocking(listOf(MENTION))
            try {
                appState.setContactNickname(PEER_ID, "Build agent")
                assertEquals("Build agent", appState.mentionDisplayNameFor(ACCOUNT_REF, MENTION))
                assertNull(appState.mentionDisplayNameFor(SECOND_ACCOUNT_REF, MENTION))
                appState.warmProfilePresentationsBlocking(listOf(PEER_ID))
                Snapshot.sendApplyNotifications()
                assertEquals("Build agent", appState.mentionDisplayNameFor(ACCOUNT_REF, MENTION))
                assertEquals(PEER_NAME, appState.mentionDisplayNameFor(SECOND_ACCOUNT_REF, MENTION))
            } finally {
                appState.setContactNickname(PEER_ID, "")
            }
        }

    private fun appState(
        accounts: List<dev.ipf.marmotkit.AccountSummaryFfi> = listOf(activeAccount()),
        profileReader: suspend (String) -> UserProfileMetadataFfi? = { id -> peerProfile().takeIf { id == PEER_ID } },
    ): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { bech32 ->
                resolverCalls.incrementAndGet()
                PEER_ID.takeIf { bech32 == MENTION }
            },
            accounts = accounts,
            activeAccountRef = ACCOUNT_REF,
            profileReader = profileReader,
            profileDisplayNameReader = { null },
            profileRefreshRequest = { refreshRequests.incrementAndGet() },
            marmotIoDispatcher = dispatcher,
        ).also { fixture = it }
    }

    private fun activeAccount() = stateBAccount(ACCOUNT_REF, ACCOUNT_ID)

    private fun secondAccount() = stateBAccount(SECOND_ACCOUNT_REF, SECOND_ACCOUNT_ID)

    private fun peerProfile() =
        UserProfileMetadataFfi(
            name = "alice",
            displayName = PEER_NAME,
            about = null,
            picture = null,
            nip05 = null,
            lud16 = null,
        )

    private companion object {
        const val ACCOUNT_REF = "primary"
        const val SECOND_ACCOUNT_REF = "secondary"
        val ACCOUNT_ID = "11".repeat(32)
        val SECOND_ACCOUNT_ID = "44".repeat(32)
        val PEER_ID = "22".repeat(32)
        val OTHER_ID = "33".repeat(32)
        const val MENTION = "npub1alicealicealice"
        const val PEER_NAME = "Alice"
    }
}
