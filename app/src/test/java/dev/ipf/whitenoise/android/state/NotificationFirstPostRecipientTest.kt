package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.NotificationTriggerFfi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationFirstPostRecipientTest {
    @Test
    fun singleSignedInAccountSkipsRosterRead() =
        runBlocking {
            val rosterReads = AtomicInteger()
            val content =
                resolve(
                    setOf("recipient"),
                    listOf("recipient", "peer"),
                    onGroupMembersRead = { rosterReads.incrementAndGet() },
                ) { error("single-account recipient label must not be read") }
            assertNull(content.recipientAccountSubtext)
            assertEquals(0, rosterReads.get())
        }

    @Test
    fun unknownRecipientSkipsRosterRead() =
        runBlocking {
            val rosterReads = AtomicInteger()
            val content =
                resolve(
                    setOf("recipient", "second"),
                    listOf("recipient", "second", "peer"),
                    recipientAccountId = null,
                    onGroupMembersRead = { rosterReads.incrementAndGet() },
                ) { error("unknown recipient label must not be read") }
            assertNull(content.recipientAccountSubtext)
            assertEquals(0, rosterReads.get())
        }

    @Test
    fun unrelatedSignedInAccountSkipsRecipientIdentityRead() =
        runBlocking {
            val content =
                resolve(setOf("recipient", "unrelated"), listOf("recipient", "peer")) {
                    error("hidden recipient label must not be read")
                }
            assertNull(content.recipientAccountSubtext)
        }

    @Test
    fun multipleRelevantAccountsKeepResolvedRecipientSubtext() =
        runBlocking {
            val content = resolve(setOf("recipient", "second"), listOf("recipient", "second", "peer")) { "Recipient" }
            assertEquals("Recipient", content.recipientAccountSubtext)
        }

    @Test
    fun unavailableRosterOmitsRecipientSubtext() =
        runBlocking {
            val content =
                resolve(setOf("recipient", "second"), emptyList()) {
                    error("inconclusive recipient label must not be read")
                }
            assertNull(content.recipientAccountSubtext)
        }

    @Test
    fun groupInviteNamesRecipientWithoutOtherSignedInMembers() =
        runBlocking {
            val content =
                resolve(
                    setOf("recipient", "unrelated"),
                    listOf("recipient", "peer"),
                    trigger = NotificationTriggerFfi.GROUP_INVITE,
                    onGroupMembersRead = { error("invite recipient subtext must not read the roster") },
                ) { "Work" }
            assertEquals("Work", content.recipientAccountSubtext)
        }

    @Test
    fun groupInviteWithSingleSignedInAccountSkipsRecipientSubtext() =
        runBlocking {
            val content =
                resolve(
                    setOf("recipient"),
                    listOf("recipient", "peer"),
                    trigger = NotificationTriggerFfi.GROUP_INVITE,
                ) { error("single-account invite must not read the recipient label") }
            assertNull(content.recipientAccountSubtext)
        }

    private suspend fun resolve(
        signedInAccountIds: Set<String>,
        memberIds: List<String>,
        recipientAccountId: String? = "recipient",
        trigger: NotificationTriggerFfi = NotificationTriggerFfi.NEW_MESSAGE,
        onGroupMembersRead: () -> Unit = {},
        recipient: (String) -> String?,
    ): NotificationFirstPostContent =
        createNotificationContentResolutionServices(
            context = RuntimeEnvironment.getApplication(),
            source =
                fakeNotificationContentSource(
                    signedInAccountIds = signedInAccountIds,
                    recipientAccountId = recipientAccountId,
                    readDisplayName = { id -> if (id == "recipient") recipient(id) ?: "Recipient" else "Sender" },
                    groupMembers = {
                        onGroupMembersRead()
                        memberIds.map { StateRecords.groupMember(it) }
                    },
                ),
        ).firstPost.resolve(
            bootstrapNotificationUpdate().copy(trigger = trigger, groupName = "Fixture group"),
            localOnly = true,
        )
}
