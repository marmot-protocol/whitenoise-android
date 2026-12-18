package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.compose.ui.geometry.Rect
import androidx.core.app.Person
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NotificationTrafficClassFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.NotificationCardContent
import dev.ipf.whitenoise.android.ui.chats.newchat.NewMessageSession
import dev.ipf.whitenoise.android.ui.chats.newchat.isPlainNameQuery
import dev.ipf.whitenoise.android.ui.chats.newchat.ownsRecipientPicker
import dev.ipf.whitenoise.android.ui.chats.newchat.presentCandidateProfile
import dev.ipf.whitenoise.android.ui.chats.newchat.usesRecipientDirectorySearch
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentMessageTarget
import dev.ipf.whitenoise.android.ui.conversation.agent.TargetAgent
import dev.ipf.whitenoise.android.ui.conversation.share.formatUserShareText
import dev.ipf.whitenoise.android.ui.conversation.share.sendSharedUsers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Cold-cache UI and surface regression tests for #5399: latest-wins profile presentation taps,
 * cold agent toggle preservation, cold nprofile identifier routing, and non-blank notification
 * MessagingStyle Person construction.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MainThreadNpubUiRegressionTest {
    private val createdAppStates = mutableListOf<WhiteNoiseAppState>()

    /** New Message may build a row before the public key cache has warmed. */
    @Test
    fun recipientProfileResolvesColdKeyAndRetainsDiscoveryContext() =
        runMainThreadTest {
            val app = createAppState(threadAssertingRuntime { PEER_NPUB })
            val metadata = UserProfileMetadataFfi("Alice", "Alice", null, null, null, null, null)
            val candidate = RecipientSearch.Candidate(PEER_HEX, "Alice", "", searchProfile = metadata)
            val origin = Rect(2f, 4f, 20f, 30f)
            app.presentCandidateProfile(candidate, origin) { true }
            awaitMainSettled { app.pendingProfileNpub != null }
            assertEquals(PEER_NPUB, app.pendingProfileNpub)
            assertEquals(metadata, app.pendingProfileMetadata)
            assertEquals(origin, app.pendingProfileOrigin)

            val other = RecipientSearch.Candidate(SECOND_HEX, "Bob", SECOND_NPUB)
            app.presentCandidateProfile(other, null) { true }
            assertEquals(SECOND_NPUB, app.pendingProfileNpub)
            assertFalse(app.pendingProfileFromDiscovery)
        }

    /** A cold profile cannot replace the next screen or cross an account reset. */
    @Test
    fun coldRecipientProfileRequiresBothPickerAndAccountToRemainCurrent() =
        runMainThreadTest {
            for (switchAccount in listOf(false, true)) {
                val app = createAppState(threadAssertingRuntime { PEER_NPUB })
                var active = true
                app.presentCandidateProfile(RecipientSearch.Candidate(PEER_HEX, "Alice", ""), null) { active }
                if (switchAccount) app.profileCacheLifetime.advance() else active = false
                awaitMainSettled {
                    app.profileScope.coroutineContext.job.children
                        .none { it.isActive }
                }
                assertNull(app.pendingProfileNpub)
            }
        }

    /** A cached row can receive a long press before the old account leaves composition. */
    @Test
    fun staleContactRowCannotOpenACachedProfile() =
        runMainThreadTest {
            val app = createAppState(threadAssertingRuntime { PEER_NPUB })
            val account = app.activeAccountRef
            val runtime = app.runtimeGeneration
            val candidate = RecipientSearch.Candidate(PEER_HEX, "Alice", PEER_NPUB)
            assertTrue(app.ownsRecipientPicker(account, runtime))
            assertFalse(app.ownsRecipientPicker(account, runtime + 1))
            app.switchMediaSessionForTest("second")
            app.presentCandidateProfile(candidate, null) { app.ownsRecipientPicker(account, runtime) }
            assertNull(app.pendingProfileNpub)
        }

    /** Friends shares the account and query with New Message, but each visit owns its own profile taps. */
    @Test
    fun backFromFriendsDropsPendingProfileEvenAfterReentry() =
        runMainThreadTest {
            val app = createAppState(threadAssertingRuntime { PEER_NPUB })
            val session = NewMessageSession { true }
            session.friendsOpen = true
            val visit = session.capturePage()
            val candidate = RecipientSearch.Candidate(PEER_HEX, "Alice", "")
            assertTrue(visit())
            app.presentCandidateProfile(candidate, null, visit)
            session.friendsOpen = false
            assertFalse(visit())
            session.friendsOpen = true
            awaitMainSettled {
                app.profileScope.coroutineContext.job.children
                    .none { it.isActive }
            }
            assertNull(app.pendingProfileNpub)
            assertFalse(visit())
            app.presentCandidateProfile(candidate, null, session.capturePage())
            awaitMainSettled { app.pendingProfileNpub != null }
            assertEquals(PEER_NPUB, app.pendingProfileNpub)
        }

    /** The profile loader accepts the account id as its fallback reference when encoding fails. */
    @Test
    fun missingRecipientEncodingDoesNotOpenAnEmptyProfile() =
        runMainThreadTest {
            val app = createAppState(threadAssertingRuntime { error("Unavailable") })
            app.presentCandidateProfile(RecipientSearch.Candidate(PEER_HEX, "Alice", ""), null) { true }
            awaitMainSettled { app.pendingProfileNpub != null }
            assertEquals(PEER_HEX, app.pendingProfileNpub)
        }

    /** Verifies a newer profile tap supersedes an earlier delayed cold async profile tap (M6). */
    @Test
    fun latestProfilePresentationTapSupersedesDelayedColdResolution() =
        runMainThreadTest {
            val firstStarted = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val runtime =
                threadAssertingRuntime { hex ->
                    if (hex == PEER_HEX) {
                        firstStarted.countDown()
                        assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                        PEER_NPUB
                    } else {
                        SECOND_NPUB
                    }
                }
            val appState = createAppState(runtime)
            try {
                appState.presentAccountProfileAsync(PEER_HEX)
                runCurrent()
                assertTrue(firstStarted.await(5, TimeUnit.SECONDS))

                appState.presentProfile(SECOND_NPUB)
                assertEquals(SECOND_NPUB, appState.pendingProfileNpub)

                releaseFirst.countDown()
                awaitMainSettled {
                    appState.profileScope.coroutineContext.job.children
                        .none { it.isActive }
                }
                assertEquals(SECOND_NPUB, appState.pendingProfileNpub)
            } finally {
                releaseFirst.countDown()
            }
        }

    /** Verifies cold agent selection preserves an existing target until resolved and respects latest tap (M9). */
    @Test
    fun coldAgentTogglePreservesExistingTargetUntilResolvedAndRespectsLatestTap() =
        runMainThreadTest {
            val bStarted = CountDownLatch(1)
            val releaseB = CountDownLatch(1)
            val runtime =
                threadAssertingRuntime { hex ->
                    if (hex == PEER_HEX) {
                        bStarted.countDown()
                        assertTrue(releaseB.await(5, TimeUnit.SECONDS))
                        PEER_NPUB
                    } else {
                        SECOND_NPUB
                    }
                }
            val appState = createAppState(runtime)
            try {
                val target = AgentMessageTarget(initial = TargetAgent(VIEWER_HEX, VIEWER_NPUB))
                target.toggle(PEER_HEX, "")
                assertEquals(VIEWER_HEX, target.agent?.pubkeyHex)

                target.toggleAsync(PEER_HEX, appState, this)
                runCurrent()
                assertTrue(bStarted.await(5, TimeUnit.SECONDS))
                assertEquals(VIEWER_HEX, target.agent?.pubkeyHex)

                target.toggle(SECOND_HEX, SECOND_NPUB)
                assertEquals(SECOND_HEX, target.agent?.pubkeyHex)
                releaseB.countDown()
                awaitMainSettled { appState.profiles.cachedNpub(PEER_HEX) == PEER_NPUB }
                assertEquals(SECOND_HEX, target.agent?.pubkeyHex)
            } finally {
                releaseB.countDown()
            }
        }

    /** Verifies cold nprofile inputs classify as identifier queries instead of plain-name directory searches (M10). */
    @Test
    fun coldNprofileQueryRoutesToIdentifierResolutionInsteadOfPlainNameSearch() {
        val coldNprofile = "nprofile1" + "q".repeat(64)
        assertFalse(isPlainNameQuery(coldNprofile) { null })
        assertFalse(isPlainNameQuery("nostr:$coldNprofile") { null })
        assertFalse(usesRecipientDirectorySearch(coldNprofile) { null })
        assertTrue(isPlainNameQuery("Alice") { null })
    }

    /** Verifies cold-cache notification formatting never constructs an empty MessagingStyle Person (M11). */
    @Test
    fun coldNotificationFormatterAndCardContentNeverProduceBlankMessagingStylePerson() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val update =
            NotificationUpdateFfi(
                notificationKey = "cold-notification-key",
                conversationKey = "cold-conversation-key",
                trigger = NotificationTriggerFfi.NEW_MESSAGE,
                trafficClass = NotificationTrafficClassFfi.STANDARD,
                accountRef = ACCOUNT_REF,
                accountIdHex = VIEWER_HEX,
                groupIdHex = GROUP_HEX,
                groupName = null,
                isDm = true,
                isMention = false,
                messageIdHex = "aa".repeat(32),
                sender = NotificationUserFfi(PEER_HEX, null, null),
                receiver = NotificationUserFfi(VIEWER_HEX, null, null),
                previewText = "hello",
                sticker = null,
                reactionEmoji = null,
                reactedToPreview = null,
                timestampMs = 1_700_000_000_000L,
                isFromSelf = false,
            )
        val formatted =
            LocalNotificationFormatter.content(
                update = update,
                context = context,
                shortNpub = { "" },
            )
        assertNotNull(formatted)
        assertTrue("senderName must be non-blank", formatted!!.senderName.isNotBlank())
        assertTrue("selfName must be non-blank", formatted.selfName.isNotBlank())
        val sender =
            Person
                .Builder()
                .setName(formatted.senderName)
                .setKey(formatted.senderKey)
                .build()
        val cardContent = NotificationCardContent(context) { _, _ -> false to null }
        val style = cardContent.messagingStyle(formatted, 10, null, sender, 1_700_000_000_000L)
        assertTrue(style.user.name?.isNotBlank() == true)
    }

    /** Sharing multiple contacts inserts all pending bubbles in picker order while the first publish blocks. */
    @Test
    fun sendSharedUsersInsertsAllPendingBubblesInPickerOrderWhileFirstPublishIsPending() =
        runMainThreadTest {
            val runtime =
                threadAssertingRuntime { hex ->
                    when (hex) {
                        PEER_HEX -> PEER_NPUB
                        SECOND_HEX -> SECOND_NPUB
                        else -> VIEWER_NPUB
                    }
                }
            val appState = createAppState(runtime)
            val firstPublishGate = CompletableDeferred<Unit>()
            val publishedTexts = mutableListOf<String>()
            val controller = sharedUserTestController(appState, firstPublishGate, publishedTexts)
            try {
                val expectedOrder = listOf(formatUserShareText(PEER_NPUB), formatUserShareText(SECOND_NPUB))
                sendSharedUsers(
                    appState = appState,
                    controller = controller,
                    candidates =
                        listOf(
                            RecipientSearch.Candidate(PEER_HEX, "Alice", "", RecipientSearch.Source.InDm),
                            RecipientSearch.Candidate(SECOND_HEX, "Bob", "", RecipientSearch.Source.InDm),
                        ),
                    onReveal = {},
                )
                awaitMainSettled { controller.timeline.size == 2 }
                assertFalse("First publish must still be pending", firstPublishGate.isCompleted)
                assertEquals(expectedOrder, controller.timeline.map { it.record.plaintext })
                firstPublishGate.complete(Unit)
                awaitMainSettled { publishedTexts.size == 2 }
                assertEquals(expectedOrder, publishedTexts)
            } finally {
                firstPublishGate.complete(Unit)
                controller.onCleared()
            }
        }

    /** Creates a conversation controller whose first text publish suspends until [firstPublishGate] completes. */
    private fun sharedUserTestController(
        appState: WhiteNoiseAppState,
        firstPublishGate: CompletableDeferred<Unit>,
        publishedTexts: MutableList<String>,
    ): ConversationController =
        ConversationController(
            appState = appState,
            initialGroup =
                StateRecords.groupRecord(
                    groupIdHex = GROUP_HEX,
                    nostrGroupIdHex = "66".repeat(32),
                    name = "Shared Contacts",
                    admins = listOf(VIEWER_HEX),
                    selfMembership = SelfMembershipFfi.MEMBER,
                ),
            textPublisher = { _, _, _, text ->
                publishedTexts += text
                if (publishedTexts.size == 1) firstPublishGate.await()
                val index = publishedTexts.size
                SendSummaryFfi(
                    published = 1u,
                    messageIds = listOf("$index".repeat(64).take(64)),
                    acceptDisposition = SendAcceptDispositionFfi.PUBLISHED,
                    maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                )
            },
            markdownParser = { EMPTY_MARKDOWN_DOCUMENT },
        ).also { it.markAuthoritativeTimelinePublishedForTest() }

    /** Builds a [WhiteNoiseAppState] backed by a thread-asserting runtime fixture. */
    private fun createAppState(runtime: MarmotInterface): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(InMemoryDraftPersistence()),
            accountIdHexResolver = { null },
            accounts = listOf(StateRecords.accountSummary(label = ACCOUNT_REF, accountIdHex = VIEWER_HEX)),
            activeAccountRef = ACCOUNT_REF,
            profileReader = { null },
            profileDisplayNameReader = { null },
            profileRefreshRequest = {},
            initialMarmotRuntime = AppMarmotRuntime("main-thread-npub-ui-test", runtime),
        ).also { createdAppStates += it }
    }

    /** Creates a [MarmotInterface] proxy that throws if npub encoding runs on the Main thread. */
    private fun threadAssertingRuntime(onNpub: (String) -> String): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (val name = method.name.substringBefore('-')) {
                "toString" -> "thread-asserting-marmot-ui"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "npub" -> {
                    if (Thread.currentThread() === Looper.getMainLooper().thread) {
                        throw AssertionError("marmot().npub() called synchronously on Main thread")
                    }
                    onNpub(args!![0] as String)
                }
                else -> error("Unexpected native call: $name")
            }
        } as MarmotInterface

    /** Runs a Main-thread test with deterministic Main scheduling and guaranteed scope teardown. */
    private fun runMainThreadTest(block: suspend TestScope.() -> Unit) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                block()
            } finally {
                try {
                    withContext(NonCancellable) {
                        createdAppStates.forEach { state ->
                            state.mutationsScope.coroutineContext.job
                                .cancelAndJoin()
                            state.profileScope.coroutineContext.job
                                .cancelAndJoin()
                        }
                        createdAppStates.clear()
                    }
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }

    /** Pumps the Main test scheduler until [condition] holds or fails cleanly after 5 seconds. */
    private suspend fun TestScope.awaitMainSettled(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            runCurrent()
            ShadowLooper.idleMainLooper()
            if (condition()) return
            if (System.nanoTime() >= deadline) break
            Thread.sleep(5)
        }
        runCurrent()
        ShadowLooper.idleMainLooper()
        assertTrue("Condition did not settle within timeout", condition())
    }

    private companion object {
        const val ACCOUNT_REF = "primary"
        val VIEWER_HEX = "11".repeat(32)
        val PEER_HEX = "22".repeat(32)
        val GROUP_HEX = "44".repeat(32)
        val SECOND_HEX = "66".repeat(32)
        const val VIEWER_NPUB = "npub1qqqqqqqqqqqqqqqqqqqqqppppppppqqqqqqqqqqqqqqqqqqqqqqqkrvh2t"
        const val PEER_NPUB = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
        const val SECOND_NPUB = "npub1zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz5q8z9w"
    }
}
