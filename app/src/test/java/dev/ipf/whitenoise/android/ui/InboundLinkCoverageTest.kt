package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.NotificationInboundState
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.ui.common.STARTUP_LOADING_TEST_TAG
import dev.ipf.whitenoise.android.ui.navigation.MainShellStateHolder
import dev.ipf.whitenoise.android.ui.navigation.withGlobalSnapshotApply
import kotlinx.coroutines.test.runTest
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

    @Test fun unknownAndMalformedLinksAreConsumedAndLeaveTheAppUsable() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val fixture = readyAccountFixture(context)
            fixture.bootstrap()
            val app = fixture.appState
            app.markDefaultNotificationsEnableAttempted()
            val shell = MainShellStateHolder(app, SavedStateHandle())
            val pending = mutableStateOf<String?>("marmot://foo")
            val handled = mutableListOf<String>()
            val visible = mutableStateOf(true)
            try {
                composeRule.setUiOtherContent {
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

    /** Reserved privileged authorities show an anti-phishing notice instead of generic unsupported-link handling. */
    @Test fun reservedPrivilegedAuthoritiesShowAntiPhishingNoticeAndAreConsumed() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val fixture = readyAccountFixture(context)
            fixture.bootstrap()
            val app = fixture.appState
            app.markDefaultNotificationsEnableAttempted()
            val shell = MainShellStateHolder(app, SavedStateHandle())
            val pending = mutableStateOf<String?>("marmot://link-device/token-123")
            val handled = mutableListOf<String>()
            val visible = mutableStateOf(true)
            try {
                composeRule.setUiOtherContent {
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
                composeRule.runOnIdle { assertEquals(listOf("marmot://link-device/token-123"), handled) }
                composeRule.onNodeWithText(context.getString(R.string.toast_blocked_privileged_link)).assertExists()
                composeRule.onNodeWithText(context.getString(R.string.toast_unsupported_link)).assertDoesNotExist()
                composeRule.runOnIdle { pending.value = "whitenoise://account-restore/backup-xyz" }
                composeRule.runOnIdle {
                    assertEquals(
                        listOf("marmot://link-device/token-123", "whitenoise://account-restore/backup-xyz"),
                        handled,
                    )
                }
                composeRule.onNodeWithText(context.getString(R.string.toast_blocked_privileged_link)).assertExists()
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
    @Test fun aRepeatedDeliveryOfTheSameLinkStillOpensTheChat() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val lookupStarted = CountDownLatch(1)
            val releaseLookup = CountDownLatch(1)
            val fixture =
                readyAccountFixture(context) { _, groupIdHex ->
                    lookupStarted.countDown()
                    releaseLookup.await()
                    chatRow(groupIdHex)
                }
            fixture.bootstrap()
            val inbound = NotificationInboundState()
            val pending = mutableStateOf<String?>(null)
            val opened = CopyOnWriteArrayList<NotificationTarget?>()
            val outcomes = CopyOnWriteArrayList<ChatLinkOutcome>()
            val state = { lookupState(fixture, pending.value, opened, outcomes) }
            try {
                // The payload writes happen outside composition. A stranded global apply notification from an
                // earlier test would otherwise keep them from ever recomposing the effect, so the first lookup
                // would never start.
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
    @Test fun theAccountChooserHoldsReadsUntilItCloses() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val fixture =
                readyAccountFixture(context, extraAccounts = listOf("second", "third")) { accountRef, groupIdHex ->
                    chatRow(groupIdHex).takeIf { accountRef != FIXTURE_ACCOUNT }
                }
            fixture.bootstrap()
            val app = fixture.appState
            app.markDefaultNotificationsEnableAttempted()
            val shell = MainShellStateHolder(app, SavedStateHandle())
            val pending = mutableStateOf<String?>(LINKED_CHAT)
            val visible = mutableStateOf(true)
            try {
                composeRule.setUiOtherContent {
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
    @Test fun anExternalLinkHeldOnlyByAnInactiveAccountShowsTheChooserInsteadOfSwitching() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val fixture =
                readyAccountFixture(context, extraAccounts = listOf("second")) { accountRef, groupIdHex ->
                    chatRow(groupIdHex).takeIf { accountRef != FIXTURE_ACCOUNT }
                }
            fixture.bootstrap()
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

    /**
     * A chat link tapped in a message and held only by an inactive account asks before switching, as an external
     * link does, so a sender cannot change the account the reader writes as.
     */
    @Test fun anInAppLinkHeldOnlyByAnInactiveAccountShowsTheChooserInsteadOfSwitching() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val fixture =
                readyAccountFixture(context, extraAccounts = listOf("second")) { accountRef, groupIdHex ->
                    chatRow(groupIdHex).takeIf { accountRef != FIXTURE_ACCOUNT }
                }
            fixture.bootstrap()
            val opened = CopyOnWriteArrayList<NotificationTarget?>()
            val outcomes = CopyOnWriteArrayList<ChatLinkOutcome>()
            var handler: InAppLinkHandler? = null
            val state = { lookupState(fixture, null, opened, outcomes) }
            try {
                withGlobalSnapshotApply {
                    composeRule.setContent {
                        val scope = rememberCoroutineScope()
                        handler =
                            remember(scope) {
                                rootInAppLinkHandler(
                                    fixture.appState,
                                    InAppChatLinkLookups(scope) { null },
                                    showOutcome = { outcomes += it },
                                    onOpen = { opened += it },
                                )
                            }
                    }
                    val app = fixture.appState
                    awaitOrReport(state) { app.phase == AppPhase.Ready && app.accounts.isNotEmpty() }
                    composeRule.runOnIdle { requireNotNull(handler).open(LINKED_CHAT) }
                    awaitOrReport(state) { outcomes.isNotEmpty() }
                    val choice = ChatLinkAccountChoice(LINKED_GROUP, listOf("second"))
                    assertEquals(listOf<ChatLinkOutcome>(ChatLinkOutcome.Choose(choice)), outcomes.toList())
                    // Nothing opens and the account stays put until the user picks it in the chooser.
                    assertTrue(opened.isEmpty())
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
        try {
            composeRule.waitUntil(TimeUnit.SECONDS.toMillis(LOOKUP_TIMEOUT_SECONDS)) {
                ShadowLooper.idleMainLooper()
                condition()
            }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("Timed out: ${state()}", timeout)
        }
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
                UiOtherFixtures.account(label, ('a' + index).toString().repeat(64))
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
    }
}
