package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatNotificationSettingsFfi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins what each mute reader returns across command, row and projection state. */
class ChatMuteOwnerTest {
    private val key = "account:group"
    private val now = 10_000L
    private val listMuted = true
    private val listMutedUntilMs = 50_000L
    private val screenRead = ChatMuteDisplay(muted = true, mutedUntilMs = 30_000L)

    private data class Case(
        val name: String,
        val committed: ChatNotificationSettingsFfi?,
        val pending: Boolean,
        val expected: ChatMuteDisplay,
        val expectedListMuted: Boolean,
        val expectedListMutedUntilMs: Long?,
    )

    private val cases =
        listOf(
            Case("no command result", null, false, screenRead, true, listMutedUntilMs),
            Case("pending command without a result yet", null, true, screenRead, true, listMutedUntilMs),
            Case(
                "settled unmute result beats the screen read and list",
                chatNotificationSettings(muted = false),
                false,
                ChatMuteDisplay(false, null),
                false,
                null,
            ),
            Case(
                "pending timed mute result",
                chatNotificationSettings(muted = true, mutedUntilMs = 20_000L),
                true,
                ChatMuteDisplay(true, 20_000L),
                true,
                20_000L,
            ),
            Case(
                "expired timed mute result reads as unmuted",
                chatNotificationSettings(muted = true, mutedUntilMs = now),
                false,
                ChatMuteDisplay(false, null),
                false,
                null,
            ),
        )

    @Test
    fun readersKeepTheirPrecedenceInEveryState() {
        cases.forEach { case ->
            val owner = ChatMuteOwner()
            if (case.committed != null) commitResult(owner, case.committed)
            if (case.pending) owner.admit(key)
            assertEquals(case.name, case.pending, owner.isPending(key))
            assertEquals(case.name, case.expected, owner.display(key, now) { screenRead })
            assertEquals(case.name, case.expectedListMuted, owner.muted(key, now) { listMuted })
            assertEquals(case.name, case.expectedListMutedUntilMs, owner.mutedUntilMs(key, now) { listMutedUntilMs })
            assertEquals(case.name, case.committed != null, owner.committedResult(key, now) != null)
        }
    }

    @Test
    fun displayUsesTheCallersReadsWithoutAnAccount() {
        val owner = ChatMuteOwner()
        commitResult(owner, chatNotificationSettings(muted = false))
        assertEquals(screenRead, owner.display(key = null, nowMillis = now) { screenRead })
    }

    @Test
    fun projectionDropsTheResultOnlyWhenItSupersedesIt() {
        val owner = ChatMuteOwner()
        commitResult(owner, chatNotificationSettings(muted = true, mutedUntilMs = 20_000L))
        val pending = owner.admit(key)
        owner.acceptProjection(key, projectedMuted = false, projectedMutedUntilMs = null)
        assertEquals("a stale projection keeps a pending result", setOf(key), owner.committedKeys)
        owner.acceptProjection(key, projectedMuted = true, projectedMutedUntilMs = 20_000L)
        assertTrue("a matching projection drops it", owner.committedKeys.isEmpty())
        runBlocking { pending.execute { commit(chatNotificationSettings(muted = false)) } }
        owner.acceptProjection(key, projectedMuted = true, projectedMutedUntilMs = null)
        assertTrue("any projection drops a settled result", owner.committedKeys.isEmpty())
    }

    @Test
    fun commandCountsAsPendingFromAdmissionUntilItFinishes() {
        val owner = ChatMuteOwner()
        val first = owner.admit(key)
        val second = owner.admit(key)
        assertEquals(setOf(key), owner.pendingKeys)
        runBlocking { first.execute { commit(chatNotificationSettings(muted = true)) } }
        assertTrue("another command is still in flight", owner.isPending(key))
        val failure =
            assertThrows(IllegalStateException::class.java) {
                runBlocking { second.execute<Unit> { error("repository failed") } }
            }
        assertEquals("repository failed", failure.message)
        assertFalse("a failed command still releases its count", owner.isPending(key))
        assertTrue(owner.pendingKeys.isEmpty())
        assertEquals(setOf(key), owner.committedKeys)
    }

    @Test
    fun aReleasedCommandCannotCommit() {
        val owner = ChatMuteOwner()
        val command = owner.admit(key)
        runBlocking { command.execute<Unit> { } }
        val failure =
            assertThrows(IllegalStateException::class.java) { command.commit(chatNotificationSettings(muted = true)) }
        assertEquals("Mute command already released", failure.message)
        assertTrue(owner.committedKeys.isEmpty())
    }

    @Test
    fun clearDropsResultsAndPendingCommands() {
        val owner = ChatMuteOwner()
        commitResult(owner, chatNotificationSettings(muted = true))
        owner.admit(key)
        owner.clear()
        assertFalse(owner.isPending(key))
        assertNull(owner.committedResult(key, now))
    }

    private fun commitResult(
        owner: ChatMuteOwner,
        settings: ChatNotificationSettingsFfi,
    ) = runBlocking { owner.admit(key).execute { commit(settings) } }
}
