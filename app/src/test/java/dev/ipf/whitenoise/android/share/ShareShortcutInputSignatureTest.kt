package dev.ipf.whitenoise.android.share

import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import dev.ipf.whitenoise.android.notifications.ConversationShortcutWrites
import dev.ipf.whitenoise.android.notifications.InFlightConversationShortcuts
import dev.ipf.whitenoise.android.notifications.NotificationPreviewPreferences
import dev.ipf.whitenoise.android.notifications.clearRevokedConversationShortcutsForAccount
import dev.ipf.whitenoise.android.notifications.setEnabled
import dev.ipf.whitenoise.android.state.ChatListItem
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * #4905: a publication whose in-memory inputs equal the last verified one returns before any ShortcutManager or
 * NotificationManager read, bitmap render or publication lock, until the verification window lapses.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ShareShortcutInputSignatureTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var clock = 1_000L
    private var held = emptyList<ShortcutInfoCompat>()
    private var writes = 0
    private var maxReads = 0
    private var existingReads = 0
    private var dynamicReads = 0
    private var cardReads = 0
    private val publisher =
        ShareShortcutPublisher(
            context = context,
            maxShortcutCount = {
                maxReads++
                8
            },
            setDynamicShortcuts = { shortcuts ->
                writes++
                held = shortcuts
                true
            },
            existingShortcuts = {
                existingReads++
                held
            },
            dynamicShortcuts = {
                dynamicReads++
                held
            },
            cardShortcutIds = {
                cardReads++
                emptySet()
            },
            unchangedInputWindowMillis = WINDOW,
            elapsedMillis = { clock },
        )

    /** Leaves no platform shortcut or kept card publication behind for the next scenario. */
    @After
    fun tearDown() {
        runBlocking { NotificationPreviewPreferences.setEnabled(context, true, scrub = { true }) }
        ShortcutManagerCompat.removeAllDynamicShortcuts(context)
        InFlightConversationShortcuts.clearForTests()
    }

    /** An unchanged chat list makes no platform read and no write after its first publication. */
    @Test
    fun unchangedInputMakesNoPlatformCall() {
        publish(chats("g1", "g2"))
        resetCounts()

        repeat(5) { publish(chats("g1", "g2")) }

        assertEquals(listOf(0, 0, 0, 0, 0), listOf(maxReads, existingReads, dynamicReads, cardReads, writes))
    }

    /** A changed title, order or preview policy still publishes. */
    @Test
    fun changedInputStillPublishes() =
        runBlocking {
            publish(chats("g1", "g2"))
            publish(chats("g2", "g1"))
            publish(listOf(chat("g2", pending = false, name = "Renamed"), chat("g1", pending = false)))
            NotificationPreviewPreferences.setEnabled(context, false, scrub = { true })
            publish(listOf(chat("g2", pending = false, name = "Renamed"), chat("g1", pending = false)))

            assertEquals(4, writes)
        }

    /** Another path rewriting a shortcut, as a notification post does, invalidates the skip at once. */
    @Test
    fun foreignShortcutWriteInvalidatesTheSkip() {
        publish(chats("g1"))
        assertEquals(true, ConversationShortcutWrites.push(context, checkNotNull(held.firstOrNull())))
        resetCounts()

        publish(chats("g1"))

        assertEquals("verified against Android again", 1, existingReads)
        assertEquals("the foreign write invalidated the publication receipt too, so it is written again", 1, writes)
    }

    /** A card holding or releasing the shortcut a publication retains for it invalidates the skip at once. */
    @Test
    fun cardHoldAndReleaseInvalidateTheSkip() {
        publish(chats("g1"))
        val reads =
            listOf(
                { InFlightConversationShortcuts.hold("conversation-card") },
                { InFlightConversationShortcuts.release("conversation-card") },
            ).map { change ->
                change()
                resetCounts()
                publish(chats("g1"))
                existingReads
            }

        assertEquals("each card change verifies against Android again", listOf(1, 1), reads)
    }

    /** A sign-out or account switch forgets the input too, so the next publication verifies again. */
    @Test
    fun forgottenPublicationsVerifyAgain() {
        publish(chats("g1"))
        clearRevokedConversationShortcutsForAccount(context, ACCOUNT, includeUnscopedLegacy = false)
        resetCounts()

        publish(chats("g1"))

        assertEquals(1, existingReads)
        assertEquals(1, writes)
    }

    /** Once the window lapses an identical input is verified against Android, catching a change only it can see. */
    @Test
    fun lapsedWindowVerifiesAgainstAndroid() {
        publish(chats("g1"))
        held = emptyList()
        clock += WINDOW - 1
        publish(chats("g1"))
        assertEquals("still inside the window", 1, writes)

        clock += 1
        publish(chats("g1"))

        assertEquals("the lost shortcut is published again", 2, writes)
    }

    /**
     * A publication replaced while its write is blocked cannot make the newer request skip: the newer request takes
     * the locked path and its inventory lands last, even when it equals the one published before.
     */
    @Test
    fun supersededBlockedWriteDoesNotLetTheNewerRequestSkip() {
        publish(chats("g1"))
        val newestIds = held.map { it.id }
        val writing = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val blocking =
            ShareShortcutPublisher(
                context = context,
                maxShortcutCount = { 8 },
                setDynamicShortcuts = { shortcuts ->
                    if (shortcuts.map { it.id } != newestIds) {
                        writing.countDown()
                        unblock.await(5, TimeUnit.SECONDS)
                    }
                    held = shortcuts
                    true
                },
                existingShortcuts = { held },
                dynamicShortcuts = { held },
                cardShortcutIds = { emptySet() },
                unchangedInputWindowMillis = WINDOW,
                elapsedMillis = { clock },
            )
        blocking.publish(ACCOUNT, chats("g1")) { it.group.name }
        val olderCurrent = AtomicBoolean(true)
        val older = thread { blocking.publish(ACCOUNT, chats("g2"), olderCurrent::get) { it.group.name } }
        assertTrue("the older write started", writing.await(5, TimeUnit.SECONDS))

        olderCurrent.set(false)
        val newer = thread { blocking.publish(ACCOUNT, chats("g1")) { it.group.name } }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (newer.isAlive && newer.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(5)
        unblock.countDown()
        older.join(5_000)
        newer.join(5_000)

        assertEquals("the newer request published after the superseded write", newestIds, held.map { it.id })
    }

    /** A rejected write is never remembered, so the next identical input retries it. */
    @Test
    fun rejectedWriteIsNotSkipped() {
        val rejecting =
            ShareShortcutPublisher(
                context = context,
                maxShortcutCount = { 8 },
                setDynamicShortcuts = {
                    writes++
                    false
                },
                existingShortcuts = { held },
                dynamicShortcuts = { held },
                cardShortcutIds = { emptySet() },
                unchangedInputWindowMillis = WINDOW,
                elapsedMillis = { clock },
            )

        repeat(2) { rejecting.publish(ACCOUNT, chats("g1")) { it.group.name } }

        assertEquals(2, writes)
    }

    private fun resetCounts() {
        maxReads = 0
        existingReads = 0
        dynamicReads = 0
        cardReads = 0
        writes = 0
    }

    private fun publish(chats: List<ChatListItem>) = publisher.publish(ACCOUNT, chats) { it.group.name }

    private fun chats(vararg groupIds: String) = groupIds.map { chat(it, pending = false) }

    private companion object {
        const val ACCOUNT = "acct"
        const val WINDOW = 30_000L
    }
}
