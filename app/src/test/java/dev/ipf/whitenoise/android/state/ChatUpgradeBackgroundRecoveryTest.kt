package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.OTHER_ACCOUNT
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** Startup recovers recorded work for a signed-in account that has no foreground chat controller. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatUpgradeBackgroundRecoveryTest {
    private val old = "aa11"
    private val head = "bb22"

    /** The startup account can remain selected while the secondary account retries its recorded move. */
    @Test
    fun restartRetriesARecordedMoveForTheSignedInSecondaryAccount() =
        runBlocking {
            installLocalStoreTestKeys()
            val context = RuntimeEnvironment.getApplication()
            val folders = ChatFolderPreferences(context)
            val folder = checkNotNull(folders.createFolder(OTHER_ACCOUNT, "Secondary folder")).id
            folders.setChatInFolder(OTHER_ACCOUNT, folder, old, true)
            folders.awaitPendingWrites()
            val resources = ChatUpgradeResources(context)
            assertEquals(head, resources.begin(OTHER_ACCOUNT, old, head) { true })
            val row = StateRecords.chatListRow(groupIdHex = head, title = "Replacement")
            val presented = MarmotWindowTestFakes.windowSnapshot(ChatListViewFfi.CHATS, listOf(row)).rows.single()
            val reads = AtomicInteger()
            NotificationBootstrapTestFixture(
                context = context,
                accounts =
                    listOf(
                        StateRecords.accountSummary(ACCOUNT, "11"),
                        StateRecords.accountSummary(OTHER_ACCOUNT, "22"),
                    ),
                initialActiveAccountRef = ACCOUNT,
                groupIdHex = head,
                emitStartupNotification = false,
                onPresentedChatListRow = { account, group ->
                    if (account == OTHER_ACCOUNT && group == old) {
                        check(reads.incrementAndGet() > 1) { "temporarily unavailable successor" }
                        presented
                    } else {
                        null
                    }
                },
            ).use { fixture ->
                fixture.bootstrap()
                awaitMainLooper { resources.pending(OTHER_ACCOUNT).isEmpty() }
                assertTrue("startup retried the secondary account's own keyed read", reads.get() >= 2)
                assertEquals(ACCOUNT, fixture.appState.activeAccountRef)
                assertEquals(setOf(head), ChatFolderPreferences(context).membershipFor(OTHER_ACCOUNT, folder))
            }
        }
}
