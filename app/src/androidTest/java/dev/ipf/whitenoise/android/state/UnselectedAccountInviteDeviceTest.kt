package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.InviteDeliveryStateFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.whitenoise.android.MdkAdoptionDeviceAcceptance
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.NotificationGroupReconciler
import dev.ipf.whitenoise.android.notifications.activeNotificationGroupIds
import dev.ipf.whitenoise.android.notifications.notificationPermissionGranted
import dev.ipf.whitenoise.android.notifications.notificationsAllowed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Two accounts share one runtime, and the invitation is for the one that is not selected (#2452).
 *
 * The receiving side is the production app state, whose own bootstrap starts the runtime and the notification listener.
 * Both tests end at what the person sees: the invitation is waiting on the invited account, and the notification
 * Android holds names that account. Nothing in either test selects it.
 */
@MdkAdoptionDeviceAcceptance
@RunWith(AndroidJUnit4::class)
class UnselectedAccountInviteDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val fixture = InviteDeliveryDeviceFixture(context, "unselected-invite")
    private var app: WhiteNoiseAppState? = null
    private var invitedGroup: String? = null

    /** Lets the app post, because without the permission it rightly drops every notification. */
    @Before
    fun allowNotifications() {
        if (!notificationPermissionGranted(context)) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        assertTrue("Android would drop the app's notifications", notificationsAllowed(context))
    }

    /** Stops the app state's own jobs before its runtime and store go away, then removes only this test's cards. */
    @After
    fun tearDown() =
        runBlocking {
            app?.let { release(it) }
            invitedGroup?.let { group ->
                invitationCards(group).forEach { card -> notifications.cancel(card.tag, card.id) }
                NotificationGroupReconciler.shared(context).request()
            }
            fixture.release()
        }

    /**
     * An invitation sent while the app was closed reaches the unselected account once startup and catch-up have run.
     * Either of the two may be what brings it, so this does not prove that catch-up does.
     */
    @Test(timeout = 240_000L)
    fun startupAndCatchUpDeliverAnInvitationToTheUnselectedAccount() =
        scenario { relay, accounts, inviter ->
            val group = inviter.invite(accounts.unselected)
            val receiver = startApp(relay, accounts)
            receiver.app.catchUpAccounts()
            assertInvitedWithoutSwitching(receiver, accounts, inviter, group)
        }

    /**
     * An app that started without a relay connection gets the waiting invitation once the relay is back. MDK sends the
     * inbox subscription again by itself when it reconnects, so nothing here runs a catch-up.
     */
    @Test(timeout = 240_000L)
    fun offlineStartDeliversTheInvitationToTheUnselectedAccountAfterReconnecting() =
        scenario { relay, accounts, inviter ->
            val group = inviter.invite(accounts.unselected)
            val offline = LoopbackNostrRelay.ConnectionHold()
            relay.connectionHold = offline
            val receiver = startApp(relay, accounts)
            assertNull(receiver.native.chatListRow(accounts.unselected.label, group))
            assertEquals(emptyList<String?>(), invitedAccountsOnCards(group))

            relay.connectionHold = null
            offline.close()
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
                schedulePushWakeRecovery = { false },
                preferences = fixture.preferences(RECEIVER),
            )
        app = started
        withTimeout(60_000L) { started.bootstrap() }
        assertEquals(AppPhase.Ready, started.phase)
        assertTrue("The notification listener did not start", started.notificationReceiverActive.value)
        return Receiver(native, started)
    }

    /**
     * The invitation is pending on the invited account only, the one notification Android holds for it names that
     * account, and the account on screen never changed. A timeout reports what MDK told the inviter, so a delivery that
     * failed names its cause.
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
        awaitInviteState("The invitation's posted notification", { notifications.activeNotifications.map { it.tag } }) {
            invitedAccountsOnCards(group).isNotEmpty()
        }
        assertEquals(listOf(accounts.unselected.label), invitedAccountsOnCards(group))
        assertEquals(emptySet<String>(), activeNotificationGroupIds(context, accounts.selected.label))
        assertNull(receiver.native.chatListRow(accounts.selected.label, group))
        assertEquals(accounts.selected.label, receiver.app.activeAccountRef)
    }

    /** The notifications Android holds for an invitation to [group], whichever account they name. */
    private fun invitationCards(group: String) =
        notifications.activeNotifications.filter { card ->
            card.notification.extras.getString(LocalNotificationFormatter.EXTRA_DISMISS_GROUP_ID) == group
        }

    /** The account each of those notifications opens. */
    private fun invitedAccountsOnCards(group: String): List<String?> =
        invitationCards(group).map { card ->
            card.notification.extras.getString(LocalNotificationFormatter.EXTRA_DISMISS_ACCOUNT_REF)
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
    private inner class Inviter(
        private val native: Marmot,
        private val account: AccountSummaryFfi,
    ) {
        /** Invites [recipient] to a new group and waits until the relay holds the Welcome. */
        suspend fun invite(recipient: AccountSummaryFfi): String {
            val invited = listOf(recipient.accountIdHex)
            val group = native.createGroup(account.label, "Unselected", invited, null).requireCreatedGroupId()
            invitedGroup = group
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
