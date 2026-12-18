package dev.ipf.whitenoise.android.notifications

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** #4905: avatar ticks with nothing pinned must not take the publication lock or query the launcher again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PinnedConversationNoPinsReceiptTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val platform = PinnedShortcutTestPlatform(context)
    private val owner = PinnedConversationShortcuts(context, platform)
    private var now = 1_000L
    private val noPins = NoPinnedConversations(windowMillis = 30_000L, elapsedMillis = { now })
    private var inventoryReads = 0

    init {
        platform.afterInventoryRead = { inventoryReads++ }
    }

    /** Only the first of many empty answers reaches the launcher. */
    @Test
    fun repeatedEmptyAnswersQueryTheLauncherOnce() {
        repeat(10) { assertFalse(owner.hasPinnedConversations(ACCOUNT, noPins)) }

        assertEquals(1, inventoryReads)
    }

    /** Without a receipt every call still queries, as before. */
    @Test
    fun noReceiptAlwaysQueries() {
        repeat(3) { assertFalse(owner.hasPinnedConversations(ACCOUNT)) }

        assertEquals(3, inventoryReads)
    }

    /** An approved pin bumps the pin write count, so the next answer is read from the launcher again. */
    @Test
    fun approvedPinInvalidatesTheEmptyAnswer() {
        assertFalse(owner.hasPinnedConversations(ACCOUNT, noPins))
        ConversationShortcutWrites.pinApproved()
        assertFalse(owner.hasPinnedConversations(ACCOUNT, noPins))

        assertEquals(2, inventoryReads)
    }

    /** Forgetting publications, as sign-out and account switch do, drops the empty answer. */
    @Test
    fun forgettingPublicationsInvalidatesTheEmptyAnswer() {
        assertFalse(owner.hasPinnedConversations(ACCOUNT, noPins))
        ConversationShortcutWrites.forgetPublications()
        assertFalse(owner.hasPinnedConversations(ACCOUNT, noPins))

        assertEquals(2, inventoryReads)
    }

    /** A pin the user drags from the launcher bumps no write count, so the empty answer expires on its own. */
    @Test
    fun emptyAnswerExpiresAfterTheWindow() {
        assertFalse(owner.hasPinnedConversations(ACCOUNT, noPins))
        now += 29_999L
        assertFalse(owner.hasPinnedConversations(ACCOUNT, noPins))
        now += 1L
        assertFalse(owner.hasPinnedConversations(ACCOUNT, noPins))

        assertEquals(2, inventoryReads)
    }

    /** An empty answer for one account is never reused for another. */
    @Test
    fun emptyAnswerIsPerAccount() {
        assertFalse(owner.hasPinnedConversations(ACCOUNT, noPins))
        assertFalse(owner.hasPinnedConversations("other-account", noPins))

        assertEquals(2, inventoryReads)
    }

    private companion object {
        const val ACCOUNT = "account"
    }
}
