package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.NotificationInboundState
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.setAppLockScreenVisibleForTest
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.ui.common.STARTUP_LOADING_TEST_TAG
import dev.ipf.whitenoise.android.ui.navigation.MainShellStateHolder
import dev.ipf.whitenoise.android.ui.navigation.withGlobalSnapshotApply
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class InboundLinkCoverageTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun personalInviteWaitsForOnboardingAndUnlockThenOnlyQueuesTheProfile() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fixture = readyAccountFixture(context)
        runBlocking { fixture.bootstrap() }
        val app = fixture.appState
        val handled = mutableListOf<String>()
        val pending = mutableStateOf<String?>(INVITE)
        setPhase(app, AppPhase.Onboarding)
        try {
            composeRule.setContent {
                InboundLinkEffect(
                    pending.value,
                    app,
                    profileEntryTicket = null,
                    onProfilePayloadHandled = {
                        handled += it
                        pending.value = null
                    },
                    onChatLinkResolved = { _, _ -> error("An invite must never open a chat") },
                    showChatLinkOutcome = { error("An invite must never resolve a chat") },
                )
            }
            composeRule.runOnIdle {
                assertNull(app.pendingProfileNpub)
                assertEquals(emptyList<String>(), handled)
                app.setAppLockScreenVisibleForTest(true)
                setPhase(app, AppPhase.Ready)
            }
            composeRule.runOnIdle {
                assertNull(app.pendingProfileNpub)
                assertEquals(emptyList<String>(), handled)
                app.setAppLockScreenVisibleForTest(false)
            }
            composeRule.runOnIdle {
                assertEquals(INVITER, app.pendingProfileNpub)
                assertEquals(listOf(INVITE), handled)
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun personalInviteForAReplacedAccountIsConsumedWithoutOpeningAProfile() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fixture = readyAccountFixture(context)
        runBlocking { fixture.bootstrap() }
        val app = fixture.appState
        val handled = mutableListOf<String>()
        try {
            composeRule.setContent {
                InboundLinkEffect(
                    INVITE,
                    app,
                    profileEntryTicket = null,
                    onProfilePayloadHandled = { handled += it },
                    onChatLinkResolved = { _, _ -> error("An invite must never open a chat") },
                    showChatLinkOutcome = { error("An invite must never resolve a chat") },
                    personalInviteAccountRef = "previous-account",
                )
            }
            composeRule.runOnIdle {
                assertNull(app.pendingProfileNpub)
                assertEquals(listOf(INVITE), handled)
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun unknownAndMalformedLinksAreConsumedAndLeaveTheAppUsable() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fixture = readyAccountFixture(context)
        runBlocking { fixture.bootstrap() }
        val app = fixture.appState
        app.markDefaultNotificationsEnableAttempted()
        val shell = MainShellStateHolder(app, SavedStateHandle())
        val pending = mutableStateOf<String?>("marmot://foo")
        val handled = mutableListOf<String>()
        val visible = mutableStateOf(true)
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    if (visible.value) {
                        WhiteNoiseApp(
                            app,
                            shell,
                            0,
                            0,
                            inboundProfilePayload = pending.value,
                            onProfilePayloadHandled = { link ->
                                handled += link
                                if (pending.value == link) pending.value = null
                            },
                        )
                    }
                }
            }
            composeRule.runOnIdle { assertEquals(listOf("marmot://foo"), handled) }
            composeRule.onNodeWithTag(STARTUP_LOADING_TEST_TAG).assertDoesNotExist()
            composeRule.onNodeWithText(context.getString(R.string.toast_unsupported_link)).assertExists()
            composeRule.onNodeWithText("Existing chat").assertExists()

            composeRule.runOnIdle { pending.value = "marmot://profile/not-an-npub" }
            composeRule.runOnIdle { assertEquals(listOf("marmot://foo", "marmot://profile/not-an-npub"), handled) }
            composeRule.onNodeWithTag(STARTUP_LOADING_TEST_TAG).assertDoesNotExist()
        } finally {
            composeRule.runOnIdle {
                visible.value = false
                shell.release()
            }
            composeRule.waitForIdle()
            fixture.close()
        }
    }

    /**
     * The same chat link delivered again while its first lookup is still reading opens the chat: the second delivery
     * restarts the lookup under its own ID instead of discarding the first as stale and losing both (#4186).
     */
    @Test
    fun aRepeatedDeliveryOfTheSameLinkStillOpensTheChat() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val lookupStarted = CountDownLatch(1)
        val releaseLookup = CountDownLatch(1)
        val fixture =
            readyAccountFixture(context) { _, groupIdHex ->
                lookupStarted.countDown()
                releaseLookup.await(LOOKUP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                chatRow(groupIdHex)
            }
        runBlocking { fixture.bootstrap() }
        val inbound = NotificationInboundState()
        val pending = mutableStateOf<String?>(null)
        val opened = CopyOnWriteArrayList<NotificationTarget?>()
        val outcomes = CopyOnWriteArrayList<ChatLinkOutcome>()
        val state = { lookupState(fixture, pending.value, opened, outcomes) }
        try {
            // The payload writes happen outside composition. A stranded global apply notification from an earlier test
            // would otherwise keep them from ever recomposing the effect, so the first lookup would never start.
            withGlobalSnapshotApply {
                composeRule.setContent {
                    InboundLinkEffect(
                        inboundProfilePayload = pending.value,
                        appState = fixture.appState,
                        profileEntryTicket = null,
                        onProfilePayloadHandled = { if (pending.value == it) pending.value = null },
                        onChatLinkResolved = { _, target -> opened += target },
                        showChatLinkOutcome = { outcomes += it },
                        routeGenerations = inbound,
                    )
                }
                // The lookup reads only signed-in accounts, so a slow start must not answer "not found" first.
                val app = fixture.appState
                awaitOrReport(state) { app.phase == AppPhase.Ready && app.accounts.isNotEmpty() }
                composeRule.runOnIdle {
                    pending.value = inbound.route(null, null, LINKED_CHAT, null, null).profilePayload
                }
                // The first lookup must be reading before the second delivery, or nothing proves a restart.
                awaitOrReport(state) { lookupStarted.count == 0L }
                composeRule.runOnIdle {
                    pending.value = inbound.route(null, null, LINKED_CHAT, pending.value, null).profilePayload
                }
                releaseLookup.countDown()
                awaitOrReport(state) { pending.value == null && opened.isNotEmpty() }

                assertEquals(listOf(chatLinkTarget(FIXTURE_ACCOUNT, LINKED_GROUP)), opened)
            }
        } finally {
            releaseLookup.countDown()
            fixture.close()
        }
    }

    /**
     * An account chooser offered for a chat link that only other accounts hold keeps the chat behind it from reading
     * until the user picks or cancels, although the link itself is already consumed (#4186).
     */
    @Test
    fun theAccountChooserHoldsReadsUntilItCloses() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fixture =
            readyAccountFixture(context, extraAccounts = listOf("second", "third")) { accountRef, groupIdHex ->
                chatRow(groupIdHex).takeIf { accountRef != FIXTURE_ACCOUNT }
            }
        runBlocking { fixture.bootstrap() }
        val app = fixture.appState
        app.markDefaultNotificationsEnableAttempted()
        val shell = MainShellStateHolder(app, SavedStateHandle())
        val pending = mutableStateOf<String?>(LINKED_CHAT)
        val visible = mutableStateOf(true)
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    if (visible.value) {
                        WhiteNoiseApp(
                            app,
                            shell,
                            0,
                            0,
                            inboundProfilePayload = pending.value,
                            onProfilePayloadHandled = { if (pending.value == it) pending.value = null },
                        )
                    }
                }
            }
            val title = context.getString(R.string.chat_link_choose_account_title)
            composeRule.waitUntil(LOOKUP_TIMEOUT_SECONDS * 1_000) {
                ShadowLooper.idleMainLooper()
                composeRule.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.runOnIdle {
                assertNull(pending.value)
                assertTrue(app.suppression.readsHeld)
            }

            composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
            composeRule.waitForIdle()

            composeRule.runOnIdle { assertFalse(app.suppression.readsHeld) }
        } finally {
            composeRule.runOnIdle {
                visible.value = false
                shell.release()
            }
            composeRule.waitForIdle()
            fixture.close()
        }
    }

    /** A chat link from another app held only by an inactive account asks before switching instead of opening it. */
    @Test
    fun anExternalLinkHeldOnlyByAnInactiveAccountShowsTheChooserInsteadOfSwitching() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fixture =
            readyAccountFixture(context, extraAccounts = listOf("second")) { accountRef, groupIdHex ->
                chatRow(groupIdHex).takeIf { accountRef != FIXTURE_ACCOUNT }
            }
        runBlocking { fixture.bootstrap() }
        val pending = mutableStateOf<String?>(null)
        val opened = CopyOnWriteArrayList<NotificationTarget?>()
        val outcomes = CopyOnWriteArrayList<ChatLinkOutcome>()
        val state = { lookupState(fixture, pending.value, opened, outcomes) }
        try {
            withGlobalSnapshotApply {
                composeRule.setContent {
                    InboundLinkEffect(
                        inboundProfilePayload = pending.value,
                        appState = fixture.appState,
                        profileEntryTicket = null,
                        onProfilePayloadHandled = { if (pending.value == it) pending.value = null },
                        onChatLinkResolved = { _, target -> opened += target },
                        showChatLinkOutcome = { outcomes += it },
                    )
                }
                val app = fixture.appState
                awaitOrReport(state) { app.phase == AppPhase.Ready && app.accounts.isNotEmpty() }
                composeRule.runOnIdle { pending.value = LINKED_CHAT }
                awaitOrReport(state) { outcomes.isNotEmpty() && opened.isNotEmpty() }

                val choice = ChatLinkAccountChoice(LINKED_GROUP, listOf("second"))
                assertEquals(listOf<ChatLinkOutcome>(ChatLinkOutcome.Choose(choice)), outcomes.toList())
                // The link is consumed with no chat to open: the chooser owns any switch.
                assertEquals(listOf<NotificationTarget?>(null), opened.toList())
                assertEquals(FIXTURE_ACCOUNT, app.activeAccountRef)
            }
        } finally {
            fixture.close()
        }
    }

    /** Waits for [condition] on the idled main looper and fails with [state], so a CI timeout names its cause. */
    private fun awaitOrReport(
        state: () -> String,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LOOKUP_TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            composeRule.waitForIdle()
            ShadowLooper.idleMainLooper()
            if (condition()) return
            Thread.sleep(POLL_MILLIS)
        }
        throw AssertionError("Timed out: ${state()}")
    }

    /** The app and route state a stalled chat-link lookup depends on, including any outcome it already reached. */
    private fun lookupState(
        fixture: NotificationBootstrapTestFixture,
        pending: String?,
        opened: List<NotificationTarget?>,
        outcomes: List<ChatLinkOutcome>,
    ): String {
        val app = fixture.appState
        return "phase=${app.phase} accounts=${app.accounts.map { it.label }} active=${app.activeAccountRef} " +
            "locked=${app.appLock.screenVisible} lockPending=${app.appLock.evaluationPending} " +
            "pending=$pending opened=$opened outcomes=$outcomes rowReads=${fixture.chatListRowCalls.get()}"
    }

    private fun setPhase(
        app: WhiteNoiseAppState,
        phase: AppPhase,
    ) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setPhase", AppPhase::class.java)
            .apply { isAccessible = true }
            .invoke(app, phase)
    }

    private fun readyAccountFixture(
        context: Context,
        extraAccounts: List<String> = emptyList(),
        onChatListRow: ((accountRef: String, groupIdHex: String) -> ChatListRowFfi?)? = null,
    ): NotificationBootstrapTestFixture {
        val accounts =
            (listOf(FIXTURE_ACCOUNT) + extraAccounts).mapIndexed { index, label ->
                AccountSummaryFfi(
                    label = label,
                    accountIdHex = ('a' + index).toString().repeat(64),
                    localSigning = true,
                    externalSigning = false,
                    signedOut = false,
                    running = true,
                    unlinked = false,
                )
            }
        val row = chatRow("b".repeat(64)).copy(title = "Existing chat", groupName = "Existing chat")
        return NotificationBootstrapTestFixture(
            context,
            accounts = accounts,
            chatListRows = listOf(row),
            emitStartupNotification = false,
            onChatListRow = onChatListRow,
        )
    }

    private companion object {
        const val FIXTURE_ACCOUNT = "fixture"
        const val LINKED_GROUP = "0123456789abcdef0123456789abcdef"
        const val LINKED_CHAT = "marmot://chat/$LINKED_GROUP"
        const val LOOKUP_TIMEOUT_SECONDS = 15L
        const val POLL_MILLIS = 20L
        const val INVITER = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
        const val INVITE = "https://www.whitenoise.chat/invite#$INVITER"
    }
}
