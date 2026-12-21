package dev.ipf.whitenoise.android.state

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.EventsSubscription
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.PendingExternalTreeInviteFfi
import dev.ipf.marmotkit.RelayEventLimitFfi
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.marmotDeploymentNeutral
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Exercises Android's invite actions against real relay delivery and an outside Blossom server. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class ExternalTreeInviteConsentDeviceTest {
    /** The receiver makes no server request on delivery or decline. Load fetches the tree and creates an invite. */
    @Test
    fun externalTreeIsReadOnlyAfterLoad() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            MarmotAndroid.initialize(context)
            val root = File(context.cacheDir, "external-tree-invite-${UUID.randomUUID()}").apply { mkdirs() }
            try {
                LoopbackNostrRelay().use { relay ->
                    ExternalTreeInviteBlossom().use { blossom ->
                        val relays = listOf(relay.url)
                        val deployment =
                            marmotDeploymentNeutral().copy(
                                relayEventLimits = listOf(RelayEventLimitFfi(relay.url, RELAY_EVENT_LIMIT_BYTES)),
                            )
                        val options =
                            MarmotOptions(
                                relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
                                deployment = deployment,
                            )
                        val senderOptions =
                            options.copy(deployment = deployment.copy(newGroupMediaEndpoints = listOf(blossom.url)))
                        val sender = Marmot.newWithConfiguration(File(root, "sender").path, relays, senderOptions)
                        try {
                            val receiver = Marmot.newWithConfiguration(File(root, "receiver").path, relays, options)
                            try {
                                withTimeout(SCENARIO_TIMEOUT_MS) {
                                    sender.start()
                                    receiver.start()
                                    val inviter = sender.createIdentity(relays, relays)
                                    val invitee = receiver.createIdentity(relays, relays)
                                    verifyConsent(sender, receiver, inviter, invitee, blossom)
                                }
                            } finally {
                                receiver.shutdownAndClose()
                            }
                        } finally {
                            sender.shutdownAndClose()
                        }
                    }
                }
            } finally {
                check(root.deleteRecursively())
            }
        }

    /** Uses two separate invites so Decline and Load each begin from an untouched pending delivery. */
    private suspend fun verifyConsent(
        sender: Marmot,
        receiver: Marmot,
        inviter: AccountSummaryFfi,
        invitee: AccountSummaryFfi,
        blossom: ExternalTreeInviteBlossom,
    ) {
        val account = invitee.label
        val failures = mutableListOf<Throwable>()
        val owner =
            PendingExternalTreeInvites(
                accountRef = account,
                readInvites = { receiver.pendingExternalTreeInvites(it) },
                acceptInvite = { ref, id -> receiver.acceptExternalTreeInvite(ref, id) },
                declineInvite = { ref, id -> receiver.declineExternalTreeInvite(ref, id) },
                accountSelection = { 0L },
                reportFailure = { _, failure -> failures += failure },
            )
        val events = receiver.subscribeEvents()
        try {
            val recipients = listOf(invitee.accountIdHex)
            val declined = sender.createGroup(inviter.label, DECLINE_GROUP, recipients, null).requireCreatedGroupId()
            val declinedInvite = awaitInvite(events, owner, account, DECLINE_GROUP)
            assertEquals(1, blossom.uploadCount)
            assertEquals(0, blossom.readCount)
            assertNull(receiver.chatListRow(account, declined))
            owner.decline(declinedInvite.deliveryIdHex)
            assertTrue(owner.invites.isEmpty())
            assertEquals(0, blossom.readCount)
            assertNull(receiver.chatListRow(account, declined))

            val loaded = sender.createGroup(inviter.label, LOAD_GROUP, recipients, null).requireCreatedGroupId()
            val loadedInvite = awaitInvite(events, owner, account, LOAD_GROUP)
            assertEquals(2, blossom.uploadCount)
            assertEquals(listOf("127.0.0.1"), loadedInvite.externalHosts.map { it.ascii })
            assertEquals(0, blossom.readCount)
            assertNull(receiver.chatListRow(account, loaded))
            owner.load(loadedInvite.deliveryIdHex)
            assertTrue("Invite actions failed: $failures", failures.isEmpty())
            assertTrue(owner.invites.isEmpty())
            assertEquals(1, blossom.readCount)
            assertTrue(receiver.chatListRow(account, loaded)?.pendingConfirmation == true)
        } finally {
            events.destroy()
        }
    }

    /** Waits for the account-scoped signal the Chats screen uses to refresh the consent card. */
    private suspend fun awaitInvite(
        events: EventsSubscription,
        owner: PendingExternalTreeInvites,
        account: String,
        name: String,
    ): PendingExternalTreeInviteFfi {
        while (true) {
            val event = checkNotNull(events.next()) { "Invite event stream closed" }
            if (isPendingExternalTreeInvitesChange(event, account)) {
                owner.refresh()
                owner.invites.firstOrNull { it.unverifiedGroupName == name }?.let { return it }
            }
        }
    }

    private companion object {
        // Above a single KeyPackage (~11 KiB) and below a 2-member inline founding Welcome (~33 KiB).
        const val RELAY_EVENT_LIMIT_BYTES = 24_000uL
        const val SCENARIO_TIMEOUT_MS = 120_000L
        const val DECLINE_GROUP = "Decline outside invite"
        const val LOAD_GROUP = "Load outside invite"
    }
}
