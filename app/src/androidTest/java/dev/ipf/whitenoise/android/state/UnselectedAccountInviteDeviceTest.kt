package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.InviteDeliveryStateFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.MdkAdoptionDeviceAcceptance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Two accounts share one runtime, and the invitation is for the one that is not selected (#2452).
 *
 * The receiving side is the production app state: its own bootstrap starts the runtime and the notification listener,
 * and its own catch-up asks the relay for what was missed. Nothing in either test selects the invited account.
 */
@MdkAdoptionDeviceAcceptance
@RunWith(AndroidJUnit4::class)
class UnselectedAccountInviteDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val fixture = InviteDeliveryDeviceFixture(context, "unselected-invite")
    private val updates = CopyOnWriteArrayList<NotificationUpdateFfi>()
    private var app: WhiteNoiseAppState? = null

    /** Stops the app state's own jobs before its runtime and store go away. */
    @After
    fun tearDown() =
        runBlocking {
            app?.let { release(it) }
            fixture.release()
        }

    /** An invitation sent while the app was closed reaches the unselected account from startup and catch-up. */
    @Test(timeout = 240_000L)
    fun startupAndCatchUpDeliverAnInvitationToTheUnselectedAccount() =
        scenario { relay, accounts, inviter ->
            val group = inviter.invite(accounts.unselected)
            val receiver = startApp(relay, accounts)
            receiver.app.catchUpAccounts()
            assertInvitedWithoutSwitching(receiver, accounts, inviter, group)
        }

    /** An app that started without a relay connection gets the waiting invitation once it is back and catches up. */
    @Test(timeout = 240_000L)
    fun catchUpAfterAnOfflineStartDeliversTheInvitationToTheUnselectedAccount() =
        scenario { relay, accounts, inviter ->
            val group = inviter.invite(accounts.unselected)
            val offline = LoopbackNostrRelay.ConnectionHold()
            relay.connectionHold = offline
            val receiver = startApp(relay, accounts)
            assertNull(receiver.native.chatListRow(accounts.unselected.label, group))
            assertTrue(updates.isEmpty())
            assertFalse("The relay let the app connect before the test did", offline.hadTimeout)

            relay.connectionHold = null
            offline.close()
            assertTrue(
                receiver.app
                    .launchCatchUpAccounts()
                    .await()
                    .succeeded,
            )
            assertInvitedWithoutSwitching(receiver, accounts, inviter, group)
        }

    /** Creates both receiving accounts, closes their runtime, and hands [body] an inviter that is online. */
    private fun scenario(body: suspend (LoopbackNostrRelay, Accounts, Inviter) -> Unit) =
        runBlocking {
            LoopbackNostrRelay(advertisedMaxLimit = RELAY_LIMIT).use { relay ->
                withTimeout(220_000L) {
                    val setup = fixture.open(RECEIVER, relay)
                    setup.start()
                    val accounts = Accounts(setup.createFixtureAccount(relay), setup.createFixtureAccount(relay))
                    fixture.close(setup)
                    val native = fixture.open("inviter", relay)
                    native.start()
                    body(relay, accounts, Inviter(native, native.createFixtureAccount(relay)))
                }
            }
        }

    /** Runs the production bootstrap with [Accounts.selected] as the account on screen. */
    private suspend fun startApp(
        relay: LoopbackNostrRelay,
        accounts: Accounts,
    ): Receiver {
        val native = fixture.open(RECEIVER, relay)
        val started =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(NoOpDraftPersistence),
                accountIdHexResolver = { ref -> accounts.all.firstOrNull { it.label == ref }?.accountIdHex ?: ref },
                accounts = accounts.all,
                activeAccountRef = accounts.selected.label,
                marmotRuntimeFactory = { AppMarmotRuntime(fixture.directory(RECEIVER).path, native) },
                notificationSubscriber = ::recordingSubscriber,
                schedulePushWakeRecovery = { false },
                preferences = fixture.preferences(RECEIVER),
            )
        app = started
        withTimeout(60_000L) { started.bootstrap() }
        assertEquals(AppPhase.Ready, started.phase)
        assertTrue("The notification listener did not start", started.notificationReceiverActive.value)
        return Receiver(native, started)
    }

    /** The production subscription, noting each update on its way to the production listener. */
    private suspend fun recordingSubscriber(marmot: MarmotInterface): AppNotificationSubscription {
        val production = subscribeToNotifications(marmot)
        return object : AppNotificationSubscription by production {
            /** Notes the update before the production listener handles it. */
            override suspend fun next(): NotificationUpdateFfi? = production.next()?.also { updates += it }
        }
    }

    /**
     * The invitation is pending on the invited account only, its notification names that account, and the account on
     * screen never changed. A timeout reports what MDK told the inviter, so a delivery that failed names its cause.
     */
    private suspend fun assertInvitedWithoutSwitching(
        receiver: Receiver,
        accounts: Accounts,
        inviter: Inviter,
        group: String,
    ) {
        val delivery: suspend () -> Any? = { inviter.deliveryTo(accounts.unselected, group) }
        awaitInviteState("The unselected account's invitation", delivery) {
            receiver.native.hasPendingInvite(accounts.unselected, group)
        }
        awaitInviteState("The invitation's notification", { updates.map { it.trigger } }) {
            invitationUpdates(group).isNotEmpty()
        }
        assertEquals(setOf(accounts.unselected.label), invitationUpdates(group).map { it.accountRef }.toSet())
        assertNull(receiver.native.chatListRow(accounts.selected.label, group))
        assertFalse(updates.any { it.accountRef == accounts.selected.label })
        assertEquals(accounts.selected.label, receiver.app.activeAccountRef)
    }

    /** The invitation notifications for [group] the app's listener received. */
    private fun invitationUpdates(group: String) =
        updates.filter { update ->
            update.trigger == NotificationTriggerFfi.GROUP_INVITE && update.groupIdHex == group
        }

    /** Ends every job the app state owns, so nothing reads the runtime once the fixture closes it. */
    private suspend fun release(started: WhiteNoiseAppState) =
        withContext(NonCancellable) {
            withContext(Dispatchers.Main.immediate) { started.accountSetup.close() }
            withTimeout(30_000L) {
                started.stopNotificationListenerForAccountTeardown()
                listOf(started.notificationScope, started.mutationsScope).forEach { scope ->
                    scope.coroutineContext[Job]?.cancelAndJoin()
                }
            }
        }

    /** The two accounts of the receiving runtime. */
    private class Accounts(
        val selected: AccountSummaryFfi,
        val unselected: AccountSummaryFfi,
    ) {
        val all = listOf(selected, unselected)
    }

    /** The app under test and the runtime it started. */
    private class Receiver(
        val native: Marmot,
        val app: WhiteNoiseAppState,
    )

    /** The other person, on a runtime of their own. */
    private class Inviter(
        private val native: Marmot,
        private val account: AccountSummaryFfi,
    ) {
        /** Invites [recipient] to a new group and waits until the relay holds the Welcome. */
        suspend fun invite(recipient: AccountSummaryFfi): String {
            val invited = listOf(recipient.accountIdHex)
            val group = native.createGroup(account.label, "Unselected", invited, null).requireCreatedGroupId()
            awaitInviteState("The stored Welcome", { deliveryTo(recipient, group) }) {
                deliveryTo(recipient, group) == InviteDeliveryStateFfi.RelayAccepted
            }
            return group
        }

        /** MDK's typed state of the invitation sent to [recipient]. */
        suspend fun deliveryTo(
            recipient: AccountSummaryFfi,
            group: String,
        ) = native.inviteDeliveryState(account, group, recipient)
    }

    private companion object {
        const val RELAY_LIMIT = 500
        const val RECEIVER = "receiver"
    }
}
