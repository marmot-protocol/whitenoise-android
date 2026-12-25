package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.marmotkit.DeviceLinkPromptFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.SignInResponseFfi
import dev.ipf.whitenoise.android.ui.devices.RuntimeSignInReview
import dev.ipf.whitenoise.android.ui.screenshot.UiOtherFixtures
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** A link request from a sign-in the user refused earlier gets one notice that says so, and can never be opened. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BlockedLinkRequestCoverageTest {
    private val prompts = mutableListOf<DeviceLinkPromptFfi>()
    private val state = appState()

    /** The blocked request is announced with its sign-in, but a tap can't open it. */
    @Test
    fun aBlockedRequestIsAnnouncedButNeverOpens() =
        runTest {
            val watcher = watcher()
            prompts += prompt("p1", 1u, SLOT)
            watcher.reread(ACCOUNT)
            val notice = checkNotNull(watcher.queue.notice)
            assertEquals(SLOT, notice.blockedSlot)
            watcher.open(notice)
            assertNull(watcher.queue.presented)
        }

    /** A request that ended for any other reason stays as quiet as before. */
    @Test
    fun otherEndedRequestsAreNotAnnounced() =
        runTest {
            val watcher = watcher()
            DeviceLinkEndReasonFfi.entries.filter { it != DeviceLinkEndReasonFfi.REJECTED }.forEach { reason ->
                prompts += prompt(reason.name, 1u, SLOT, DeviceLinkPromptStateFfi.Ended(reason))
            }
            watcher.reread(ACCOUNT)
            assertNull(watcher.queue.notice)
        }

    /** Another device's open request takes the notice, and the blocked one waits behind it. */
    @Test
    fun anOpenRequestComesFirst() =
        runTest {
            val watcher = watcher()
            prompts += prompt("blocked", 1u, SLOT)
            prompts += prompt("open", 2u, OTHER_SLOT, DeviceLinkPromptStateFfi.Preparing)
            watcher.reread(ACCOUNT)
            assertEquals("open", watcher.queue.notice?.promptId)
            watcher.dismiss(checkNotNull(watcher.queue.notice))
            assertEquals("blocked", watcher.queue.notice?.promptId)
        }

    /** Dismissing covers the sign-in's other requests too, now and after a restart, but no other sign-in's. */
    @Test
    fun aDismissedNoticeStaysAwayForThatSignIn() =
        runTest {
            val watcher = watcher()
            prompts += prompt("p1", 1u, SLOT)
            prompts += prompt("p2", 2u, SLOT)
            watcher.reread(ACCOUNT)
            watcher.dismiss(checkNotNull(watcher.queue.notice))
            assertNull(watcher.queue.notice)

            prompts += prompt("p3", 3u, SLOT)
            val restarted = watcher()
            restarted.reread(ACCOUNT)
            assertNull(restarted.queue.notice)

            prompts += prompt("p4", 4u, OTHER_SLOT)
            restarted.reread(ACCOUNT)
            assertEquals("p4", restarted.queue.notice?.promptId)
        }

    /** Without a sign-in to remember, dismissing covers only the request on screen. */
    @Test
    fun aRequestWithoutASignInIsDismissedAlone() =
        runTest {
            val watcher = watcher()
            prompts += prompt("p1", 1u, null)
            watcher.reread(ACCOUNT)
            watcher.dismiss(checkNotNull(watcher.queue.notice))
            assertNull(watcher.queue.notice)
            prompts += prompt("p2", 2u, null)
            watcher.reread(ACCOUNT)
            assertEquals("p2", watcher.queue.notice?.promptId)
        }

    /** When a refused sign-in appeared is kept, because MDK stops listing it, and leaves with the account. */
    @Test
    fun theRefusedSignInsDateIsKeptUntilTheAccountLeaves() {
        val request = DeviceLinkRequest(ACCOUNT, "p1", 1, open = false, blockedSlot = SLOT)
        state.signInAlerts.publish(ACCOUNT, ACCOUNT_ID, listOf(alertSignIn(SLOT)), emptyList())
        val appearedAt = alertSignIn(SLOT).appearedAt.toLong()
        runBlocking { RuntimeSignInReview(state).answerSignIn(ACCOUNT, SLOT, SignInResponseFfi.REJECT) }
        state.signInAlerts.publish(ACCOUNT, ACCOUNT_ID, emptyList(), emptyList())
        assertEquals(appearedAt, state.blockedSignInAppearedAt(request))

        state.signInAlerts.wipe(ACCOUNT, ACCOUNT_ID)
        assertNull(state.blockedSignInAppearedAt(request))
    }

    /** A watcher over [prompts] that remembers dismissed notices on this device's storage. */
    private fun watcher() =
        DeviceLinkRequestWatcher(
            readSnapshot = {
                DeviceLinkSnapshotFfi(
                    newDevice = null,
                    prompts = prompts.toList(),
                    moves = emptyList(),
                    deviceGroupStalled = false,
                )
            },
            blockedNotices = AppBlockedLinkNotices(state),
        )

    /** A request in [state], refused for its sign-in by default. */
    private fun prompt(
        id: String,
        requestedAt: ULong,
        slot: String?,
        state: DeviceLinkPromptStateFfi = DeviceLinkPromptStateFfi.Ended(DeviceLinkEndReasonFfi.REJECTED),
    ) = DeviceLinkPromptFfi(promptId = id, slotIdHex = slot, requestedAt = requestedAt, state = state)

    /** App state with one signed-in account whose sign-in answers MDK accepts. */
    private fun appState(): WhiteNoiseAppState {
        val unexpected =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, _ -> error("Unexpected native method: ${method.name}") } as MarmotInterface
        val native =
            object : MarmotInterface by unexpected {
                override suspend fun answerSignIn(
                    accountRef: String,
                    slotIdHex: String,
                    response: SignInResponseFfi,
                ) = Unit
            }
        return WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext<Context>(),
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { null },
            accounts = listOf(AccountSummaryFfi(ACCOUNT, ACCOUNT_ID, true, false, false, true, false)),
            activeAccountRef = ACCOUNT,
            initialMarmotRuntime = AppMarmotRuntime("test", native),
            marmotIoDispatcher = Dispatchers.Unconfined,
        )
    }

    private companion object {
        const val ACCOUNT = "account"
        val ACCOUNT_ID = "ab".repeat(32)
        val SLOT = "01".repeat(16)
        val OTHER_SLOT = "02".repeat(16)
    }
}
