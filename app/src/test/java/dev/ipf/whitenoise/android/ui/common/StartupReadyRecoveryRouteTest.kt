package dev.ipf.whitenoise.android.ui.common

import android.content.Context
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.notifications.setAppLockScreenVisibleForTest
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.WhiteNoiseApp
import dev.ipf.whitenoise.android.ui.navigation.MainShellStateHolder
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Exercises root startup recovery and account handoff while the next native read is held open. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class StartupReadyRecoveryRouteTest {
    @get:Rule val composeRule = createComposeRule()

    /** Once startup ends the visible account, only loading covers the wait for the next local chat list. */
    @Test
    fun rootHidesEndedAccountWhileItsSuccessorLoads() {
        val accounts = CopyOnWriteArrayList(listOf(account(), UiOtherFixtures.account(SUCCESSOR, "b".repeat(64))))
        val readingSuccessor = CountDownLatch(1)
        val releaseSuccessor = CountDownLatch(1)
        NotificationBootstrapTestFixture(
            context,
            accounts = accounts,
            chatListRows = listOf(row()),
            initiallyBlockRuntimeStartSynchronously = true,
            emitStartupNotification = false,
            onRuntimeStart = { accounts[0] = account().copy(signedOut = true) },
            onPresentedChatList = { label ->
                if (label == ACCOUNT) {
                    listOf(row())
                } else {
                    readingSuccessor.countDown()
                    check(releaseSuccessor.await(30, TimeUnit.SECONDS))
                    emptyList()
                }
            },
        ).use { fixture ->
            val app = fixture.appState
            val shell = MainShellStateHolder(app, SavedStateHandle())
            val visible = mutableStateOf(true)
            app.markDefaultNotificationsEnableAttempted()
            composeRule.setContent {
                WhiteNoiseTheme(darkTheme = false) { if (visible.value) WhiteNoiseApp(app, shell, 0, 0) }
            }
            try {
                waitForStartup { app.phase == AppPhase.Ready }
                composeRule.onNodeWithText(TITLE).assertIsDisplayed()
                composeRule.mainClock.autoAdvance = false
                fixture.allowRuntimeStart()
                waitForStartup { readingSuccessor.count == 0L }
                composeRule.mainClock.advanceTimeByFrame()
                composeRule.mainClock.advanceTimeByFrame()
                composeRule.onNodeWithText(TITLE).assertDoesNotExist()
                composeRule.onNodeWithTag(STARTUP_LOADING_TEST_TAG).assertIsDisplayed()
                composeRule.onRoot().captureRoboImage("src/test/snapshots/startup_ended_account_handoff_light.png")
                composeRule.mainClock.autoAdvance = true
                releaseSuccessor.countDown()
                waitForStartup { app.bootstrapCompleted }
                assertEquals(SUCCESSOR, app.activeAccountRef)
            } finally {
                composeRule.mainClock.autoAdvance = true
                fixture.allowRuntimeStart()
                releaseSuccessor.countDown()
                composeRule.runOnIdle {
                    visible.value = false
                    shell.release()
                }
                composeRule.waitForIdle()
            }
        }
    }

    /** Drains main-looper work posted from native IO without advancing the Compose animation clock. */
    private fun waitForStartup(predicate: () -> Boolean) {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            predicate()
        }
    }

    /** Recovery stays visible across Retry without re-opening native work or consuming a restored route. */
    @Test fun rootRendersRecoveryWithoutRemountingTheBindOrRestoringProtectedContent() {
        val pending = CompletableDeferred<Unit>()
        val opens = AtomicInteger()
        val visible = mutableStateOf(true)
        val app = readyState()
        app.liveSubscriptionOverrides.chatList = heldInitialSubscriptions(pending, opens)
        val savedState = pendingSavedRoute()
        val shell = MainShellStateHolder(app, savedState)
        val controller = shell.chatsController(app.activeAccountRef, app.runtimeGeneration)
        composeRule.setContent { WhiteNoiseTheme { if (visible.value) WhiteNoiseApp(app, shell, 0, 0) } }
        try {
            composeRule.waitUntil(timeoutMillis = 5_000L) { opens.get() == 1 }
            repeat(3) {
                // The controller integration tests exercise the full timed wait; here its deadline
                // publisher drives the real root, rather than supplying a fabricated ErrorPresentation.
                composeRule.runOnIdle { controller.publishInitialLoadTimeout(controller.bindEpoch) }
                composeRule.onNodeWithTag(STARTUP_FAILURE_TEST_TAG).assertExists()
                composeRule.onNodeWithTag(WARM_RESUME_USEFUL_SURFACE_TEST_TAG).assertDoesNotExist()
                if (it == 0) {
                    composeRule.onRoot().captureRoboImage("src/test/snapshots/startup_local_projection_recovery.png")
                }
                composeRule.onNodeWithTag(STARTUP_RETRY_TEST_TAG).performClick()
                composeRule.onNodeWithTag(STARTUP_LOADING_TEST_TAG).assertExists()
                assertEquals(1, opens.get())
                assertEquals(0L, controller.retryGeneration)
                assertFalse(controller.hasLoadedLocalSnapshot)
                assertTrue(shell.hasSavedConversationRoute)
                assertNull(shell.selectedChat.value)
            }
            composeRule.runOnIdle {
                controller.publishInitialLoadTimeout(controller.bindEpoch)
                app.setAppLockScreenVisibleForTest(true)
            }
            composeRule.onNodeWithTag(STARTUP_FAILURE_TEST_TAG).assertDoesNotExist()
            assertTrue(shell.hasSavedConversationRoute)
        } finally {
            composeRule.runOnIdle {
                visible.value = false
                shell.release()
            }
            pending.complete(Unit)
            composeRule.waitForIdle()
        }
    }

    /** A held native open makes any accidental preparation/shell remount observable. */
    private fun heldInitialSubscriptions(
        pending: CompletableDeferred<Unit>,
        opens: AtomicInteger,
    ) = ChatListLiveSubscriptions(
        openChatListWindow = { _, _ ->
            opens.incrementAndGet()
            pending.await()
            error("synthetic initial read failure")
        },
        openChats = { _, _ -> error("initial window has not completed") },
    )

    /** Lightweight process-restored keys must survive recovery until an authoritative snapshot arrives. */
    private fun pendingSavedRoute() =
        SavedStateHandle(
            mapOf(
                "main_shell_selected_account_ref" to "startup-account",
                "main_shell_selected_group_id" to "ab".repeat(32),
            ),
        )

    /** Seeds only completed bootstrap; the first chat projection still runs through the actual bind. */
    private fun readyState(): WhiteNoiseAppState =
        UiOtherFixtures
            .appState(
                ApplicationProvider.getApplicationContext<Context>(),
                "startup-account",
                accounts = listOf(UiOtherFixtures.account("startup-account", "aa".repeat(32))),
                accountIdHexResolver = { "aa".repeat(32) },
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            ).also { state ->
                WhiteNoiseAppState::class.java
                    .getDeclaredMethod("setPhase", AppPhase::class.java)
                    .apply { isAccessible = true }
                    .invoke(state, AppPhase.Ready)
                listOf("bootstrapCompleted", "networkNotificationRecoverySuppressed").forEach { name ->
                    WhiteNoiseAppState::class.java
                        .getDeclaredField(name)
                        .apply { isAccessible = true }
                        .setBoolean(state, true)
                }
                state.markDefaultNotificationsEnableAttempted()
            }

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** The background-runtime entry point cannot reclaim a post-Ready projection failure as bootstrap loading. */
    @Test fun backgroundRecoveryPreservesPostReadyProjectionFailure() {
        val fixture =
            NotificationBootstrapTestFixture(
                context = context,
                accounts = listOf(account()),
                chatListRows = listOf(row()),
                emitStartupNotification = false,
            )
        runBlocking { fixture.bootstrap() }
        val app = fixture.appState
        // Remove only the transient handoff so this bind must obtain its own authoritative local snapshot.
        app.consumeAccountSwitchLocalSnapshot(ACCOUNT)
        val pending = CompletableDeferred<Unit>()
        val opens = AtomicInteger()
        app.liveSubscriptionOverrides.chatList = heldSubscriptions(pending, opens)
        app.markDefaultNotificationsEnableAttempted()
        val visible = mutableStateOf(true)
        val shell = MainShellStateHolder(app, SavedStateHandle())
        val controller = shell.chatsController(app.activeAccountRef, app.runtimeGeneration)
        composeRule.setContent { WhiteNoiseTheme { if (visible.value) WhiteNoiseApp(app, shell, 0, 0) } }
        try {
            composeRule.waitUntil(timeoutMillis = 5_000L) { opens.get() == 1 }
            composeRule.runOnIdle { controller.publishInitialLoadTimeout(controller.bindEpoch) }
            val failure = controller.error
            composeRule.onNodeWithTag(STARTUP_FAILURE_TEST_TAG).assertIsDisplayed()
            assertBackgroundRuntimePreservesReady(fixture)
            composeRule.onNodeWithTag(STARTUP_FAILURE_TEST_TAG).assertIsDisplayed()
            composeRule.onNodeWithTag(STARTUP_LOADING_TEST_TAG).assertDoesNotExist()
            composeRule.runOnIdle {
                assertEquals(AppPhase.Ready, app.phase)
                assertSame(failure, controller.error)
                assertFalse(controller.hasLoadedLocalSnapshot)
                assertEquals(1, opens.get())
            }
        } finally {
            composeRule.runOnIdle {
                visible.value = false
                shell.release()
            }
            pending.complete(Unit)
            composeRule.waitForIdle()
            fixture.close()
        }
    }

    /** Keeps only this initial projection pending while the existing runtime/receiver remains operational. */
    private fun heldSubscriptions(
        pending: CompletableDeferred<Unit>,
        opens: AtomicInteger,
    ) = ChatListLiveSubscriptions(
        openChatListWindow = { _, _ ->
            opens.incrementAndGet()
            pending.await()
            error("held projection released during teardown")
        },
        openChats = { _, _ -> error("initial projection remains held") },
    )

    /** Samples the real background entry point throughout its receiver work instead of replacing phase by hand. */
    private fun assertBackgroundRuntimePreservesReady(fixture: NotificationBootstrapTestFixture) =
        runBlocking {
            val recovery = async { fixture.ensureNotificationRuntimeStarted() }
            var reclaimedLoading = false
            while (!recovery.isCompleted) {
                reclaimedLoading = reclaimedLoading || fixture.appState.phase == AppPhase.Bootstrapping
                yield()
            }
            recovery.await()
            assertFalse("background recovery must not reclaim bootstrap loading", reclaimedLoading)
        }

    /** Supplies an authenticated local account through the existing bootstrap FFI fixture. */
    private fun account() = UiOtherFixtures.account(ACCOUNT, "a".repeat(64))

    /** The local projection belongs to one stable native group identity throughout reconciliation. */
    private fun row() =
        UiOtherFixtures.chatListRow(GROUP_ID, TITLE).copy(
            groupName = TITLE,
            conversationCreatedAt = 1uL,
            activitySortAt = 1uL,
            updatedAt = 1uL,
            conversationKind = ChatConversationKindFfi.GROUP,
        )

    private companion object {
        const val ACCOUNT = "local-startup-account"
        const val SUCCESSOR = "successor-startup-account"
        const val GROUP_ID = "1111111111111111111111111111111111111111111111111111111111111111"
        const val TITLE = "Persisted local startup room"
    }
}
