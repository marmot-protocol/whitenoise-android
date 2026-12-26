package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatNotificationModeFfi
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A chat alert save across overlapping taps, account switches, sign-out, wipe and signing back in (#5283), through
 * the production save and its MDK and preference writes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatAlertSaveLifetimeTest {
    /**
     * Two saves for one chat run in tap order: turning Group messages off while an earlier save that turns it on is
     * still inside MDK leaves it off, because the later save waits for the earlier one instead of finishing first.
     */
    @Test
    fun overlappingSavesForOneChatKeepTapOrder() =
        runTest {
            val (state, gateway) = chatModeState(mdk = Dispatchers.IO)
            val release = CountDownLatch(1)
            try {
                val group = NotificationChannelSpec.GROUP_MESSAGES
                gateway.settings["alice" to "group"] =
                    gateway.read("alice", "group").copy(mode = ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY)
                val inMdk = CompletableDeferred<Unit>()
                gateway.duringModeWrite = { holdInMdk(inMdk, release) }
                state.joiningOwnedWork {
                    val on = launch { state.saveAlertChoice("alice", "group", group, true) }
                    inMdk.await()
                    val off = launch { state.saveAlertChoice("alice", "group", group, false) }
                    awaitInRealTime { state.conversationAlertPreferences.choice("alice", "group", group) != null }
                    release.countDown()
                    joinAll(on, off)
                }
                assertEquals(false, state.conversationAlertPreferences.choice("alice", "group", group))
                assertEquals(ChatNotificationModeFfi.ALL, gateway.mode("alice", "group"))
            } finally {
                release.countDown()
                joinScopesAndResetMain(state)
            }
        }

    /**
     * A save still inside MDK when its account is signed out and wiped writes nothing once it resumes: the wiped
     * account gets no alert choice, owed mode or plaintext group id back on disk, and no rollback reaches MDK.
     */
    @Test
    fun saveResumingAfterTheAccountWipeWritesNothing() =
        runTest {
            val (state, gateway) = chatModeState(mdk = Dispatchers.IO)
            val release = CountDownLatch(1)
            try {
                val group = NotificationChannelSpec.GROUP_MESSAGES
                gateway.settings["alice" to "group"] =
                    gateway.read("alice", "group").copy(mode = ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY)
                val inMdk = CompletableDeferred<Unit>()
                gateway.duringModeWrite = { holdInMdk(inMdk, release) }
                var mdkWrites = 0
                state.joiningOwnedWork {
                    val save = launch { state.saveAlertChoice("alice", "group", group, true) }
                    inMdk.await()
                    mdkWrites = gateway.writes
                    state.accountSession.teardownSuppression.suppressing("alice") {
                        // The wipe's own cleanup, as finishRevokedAccountWipe runs it.
                        state.chatMutePreferences.removeAccount("alice")
                        assertTrue(state.conversationAlertPreferences.clearAccount("alice"))
                        release.countDown()
                        save.join()
                    }
                }
                val alerts = state.appContext.getSharedPreferences(CONVERSATION_ALERTS, Context.MODE_PRIVATE)
                assertEquals(emptyList<String>(), alerts.all.keys.filter { it.startsWith(sha256Hex("alice")) })
                assertNull(state.conversationAlertPreferences.choice("alice", "group", group))
                assertNull(state.chatMutePreferences.pendingMode("alice", "group"))
                assertEquals(mdkWrites, gateway.writes)
            } finally {
                release.countDown()
                joinScopesAndResetMain(state)
            }
        }

    /** Switching to another account while a save is inside MDK still finishes it, because the user already chose it. */
    @Test
    fun switchingAccountsDuringASaveStillFinishesIt() =
        runTest {
            val (state, gateway) = chatModeState()
            try {
                val group = NotificationChannelSpec.GROUP_MESSAGES
                gateway.settings["alice" to "group"] =
                    gateway.read("alice", "group").copy(mode = ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY)
                gateway.duringModeWrite = { state.switchActiveAccountForTest("bob") }
                assertTrue(state.joiningOwnedWork { state.saveAlertChoice("alice", "group", group, true) })
                assertEquals(ChatNotificationModeFfi.ALL, gateway.mode("alice", "group"))
                assertEquals(true, state.conversationAlertPreferences.choice("alice", "group", group))
                assertNull(state.toast)
            } finally {
                joinScopesAndResetMain(state)
            }
        }

    /**
     * Signing out while a save from Only mentions is inside MDK's move to All leaves the retained account consistent.
     * The category write and the rollback are refused, so the mentions-only choice the save recorded first stays owed:
     * the account shows Only mentions with its categories as they were, and the next launch moves MDK back to direct
     * mentions only.
     */
    @Test
    fun signOutDuringASaveLeavesTheRetainedAccountMentionsOnly() =
        runTest {
            val (state, gateway) = chatModeState(mdk = Dispatchers.IO)
            val release = CountDownLatch(1)
            try {
                val group = NotificationChannelSpec.GROUP_MESSAGES
                gateway.settings["alice" to "group"] =
                    gateway.read("alice", "group").copy(mode = ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY)
                assertTrue(state.conversationAlertPreferences.setEnabled("alice", "group", group, false))
                val inMdk = CompletableDeferred<Unit>()
                gateway.duringModeWrite = { holdInMdk(inMdk, release) }
                state.joiningOwnedWork {
                    val save = launch { state.saveAlertChoice("alice", "group", group, true) }
                    inMdk.await()
                    state.signOutAndBackIn("alice") {
                        release.countDown()
                        save.join()
                    }
                }
                assertEquals(ChatNotifyMode.MENTIONS_ONLY, state.conversationNotifyModeOrNull("alice", "group"))
                assertEquals(false, state.conversationAlertPreferences.choice("alice", "group", group))
                gateway.duringModeWrite = {}
                state.migrateLegacyMutePreferences()
                assertEquals(ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY, gateway.mode("alice", "group"))
                assertNull(state.chatMutePreferences.pendingMode("alice", "group"))
            } finally {
                release.countDown()
                joinScopesAndResetMain(state)
            }
        }

    /**
     * A save still waiting on MDK's mode read when its account signs out writes nothing once it resumes, although the
     * same label is signed back in by then, because it belongs to the earlier signing session.
     */
    @Test
    fun saveFromBeforeASignOutWritesNothingAfterTheSameLabelSignsBackIn() =
        runTest {
            val (state, gateway) = chatModeState(mdk = Dispatchers.IO)
            val release = CountDownLatch(1)
            try {
                val group = NotificationChannelSpec.GROUP_MESSAGES
                gateway.settings["alice" to "group"] =
                    gateway.read("alice", "group").copy(mode = ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY)
                val inMdk = CompletableDeferred<Unit>()
                gateway.duringRead = { holdInMdk(inMdk, release) }
                state.joiningOwnedWork {
                    val save = launch { state.saveAlertChoice("alice", "group", group, true) }
                    inMdk.await()
                    state.signOutAndBackIn("alice")
                    release.countDown()
                    save.join()
                }
                assertEquals(ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY, gateway.mode("alice", "group"))
                assertEquals(0, gateway.writes)
                assertNull(state.conversationAlertPreferences.choice("alice", "group", group))
                assertNull(state.chatMutePreferences.pendingMode("alice", "group"))
            } finally {
                release.countDown()
                joinScopesAndResetMain(state)
            }
        }

    /** Signals [inMdk] from inside an MDK call, then holds that call on its real thread until [release] opens. */
    private fun holdInMdk(
        inMdk: CompletableDeferred<Unit>,
        release: CountDownLatch,
    ) {
        inMdk.complete(Unit)
        release.await(HOLD_SECONDS, TimeUnit.SECONDS)
    }

    /** Waits up to [OVERLAP_MILLIS] of real time for [condition], since the writes it watches run on real threads. */
    private suspend fun awaitInRealTime(condition: () -> Boolean) {
        withContext(Dispatchers.Default) { withTimeoutOrNull(OVERLAP_MILLIS) { while (!condition()) delay(5) } }
    }

    /** The lowercase SHA-256 hex the alert store prefixes an account's keys with. */
    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * Signs [accountRef] out inside a teardown bracket the way sign-out does, runs [whileSignedOut], then lists the
     * same label as signed in again.
     */
    private suspend fun WhiteNoiseAppState.signOutAndBackIn(
        accountRef: String,
        whileSignedOut: suspend () -> Unit = {},
    ) {
        val signedIn = accounts
        accountSession.teardownSuppression.suppressing(accountRef) {
            setAccountsForTest(signedIn.map { if (it.label == accountRef) it.copy(signedOut = true) else it })
            whileSignedOut()
        }
        setAccountsForTest(signedIn)
    }

    /** Replaces the listed accounts through the private setter account refreshes use. */
    private fun WhiteNoiseAppState.setAccountsForTest(accounts: List<AccountSummaryFfi>) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setAccounts", List::class.java)
            .apply { isAccessible = true }
            .invoke(this, accounts)
    }

    private companion object {
        /** How long an overlapping save gets to finish when nothing holds it back. */
        const val OVERLAP_MILLIS = 300L

        /** The longest an MDK call is held before the test lets it go anyway. */
        const val HOLD_SECONDS = 10L
    }
}
