package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.state.DisappearingReadFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.DisappearingReadFixtures.FIRST
import dev.ipf.whitenoise.android.state.DisappearingReadFixtures.PAST_EXPIRES_AT
import dev.ipf.whitenoise.android.state.DisappearingReadFixtures.READ_ANCHORED_DEADLINE_MILLIS
import dev.ipf.whitenoise.android.state.DisappearingReadFixtures.SECOND
import dev.ipf.whitenoise.android.state.DisappearingReadFixtures.readCursorRow
import dev.ipf.whitenoise.android.state.DisappearingReadFixtures.withMarkReadController
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regressions for the visit-start read cursor of a chat opened without its chat-list row: it comes from MDK's first
 * answer, visible reads wait for it, and a late cursor keeps saved reads from restarting retention.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class DisappearingVisitStartReadTest {
    /** A chat opened before its row keeps the late row's saved cursor confirmed, so re-reading it never anchors. */
    @Test
    fun lateFirstRowFixesTheVisitStartCursorSoItsSavedReadKeepsItsDeadline() =
        runBlocking {
            val savedRow = readCursorRow(lastReadId = SECOND, lastReadAt = 200uL)
            withMarkReadController(initialRow = null, onRead = { savedRow }) { mounted ->
                assertNull(mounted.visitStartRead.value)

                mounted.applyAuthoritativeChatListRow(ACCOUNT_REF, savedRow)
                mounted.markReadUpTo(SECOND)

                assertEquals(SECOND, mounted.visitStartRead.value?.messageId)
                assertTrue(mounted.readAnchoredAtSeconds.isEmpty())
                assertFalse(checkNotNull(mounted.retainedExpiryRow(SECOND)).second.deferSendTimeExpiry)
            }
        }

    /** A chat opened without its row holds its first read until its cursor is known, so no echo is taken for it. */
    @Test
    fun firstReadWaitsForTheVisitStartCursorSoItsEchoIsNeverTakenForIt() =
        runBlocking {
            val markedRow = readCursorRow(lastReadId = SECOND, lastReadAt = 200uL)
            var calls = 0
            withMarkReadController(
                initialRow = null,
                onRead = { mounted ->
                    calls += 1
                    mounted.applyAuthoritativeChatListRow(ACCOUNT_REF, markedRow)
                    markedRow
                },
            ) { mounted ->
                coroutineScope {
                    val read = async { mounted.markReadUpTo(SECOND) }
                    yield()
                    // Held before any read state changes: the optimistic cursor is still unset.
                    assertNull(mounted.lastReadMessageId)

                    val firstRow = readCursorRow(lastReadId = null, lastReadAt = null)
                    mounted.applyAuthoritativeChatListRow(ACCOUNT_REF, firstRow)
                    read.await()
                }

                assertEquals(1, calls)
                assertNull(checkNotNull(mounted.visitStartRead.value).messageId)
                assertEquals(READ_ANCHORED_DEADLINE_MILLIS, mounted.retainedRowExpiryDeadlineMillis(SECOND))
            }
        }

    /** A read that fails before a late saved cursor arrives cannot make that cursor look newly read. */
    @Test
    fun failedReadBeforeALateSavedCursorKeepsThatCursorsDeadline() =
        runBlocking {
            val savedRow = readCursorRow(lastReadId = SECOND, lastReadAt = 200uL)
            var calls = 0
            withMarkReadController(
                initialRow = null,
                onRead = {
                    calls += 1
                    if (calls == 1) throw IllegalStateException("mark read failed")
                    savedRow
                },
            ) { mounted ->
                coroutineScope {
                    val viewedFirst = async { runCatching { mounted.markReadUpTo(FIRST) } }
                    yield()
                    mounted.applyAuthoritativeChatListRow(ACCOUNT_REF, savedRow)
                    viewedFirst.await()
                }
                mounted.markReadUpTo(SECOND)

                assertEquals(2, calls)
                assertNull(mounted.readAnchoredAtSeconds[SECOND])
                assertEquals(PAST_EXPIRES_AT.toLong() * 1_000L, mounted.retainedRowExpiryDeadlineMillis(SECOND))
            }
        }

    /** A failed read-state answer leaves the cursor unset, so a late saved row fixes it and keeps its deadline. */
    @Test
    fun failedReadStateAnswerLeavesTheCursorForALateSavedRow() =
        runBlocking {
            val savedRow = readCursorRow(lastReadId = SECOND, lastReadAt = 200uL)
            withMarkReadController(initialRow = null, onRead = { savedRow }) { mounted ->
                // The fixture rejects initializeChatReadState, standing in for a failed native answer.
                mounted.initializeReadState(ACCOUNT_REF)
                assertNull(mounted.visitStartRead.value)

                mounted.applyAuthoritativeChatListRow(ACCOUNT_REF, savedRow)
                mounted.markReadUpTo(SECOND)

                assertEquals(SECOND, mounted.visitStartRead.value?.messageId)
                assertNull(mounted.readAnchoredAtSeconds[SECOND])
                assertEquals(PAST_EXPIRES_AT.toLong() * 1_000L, mounted.retainedRowExpiryDeadlineMillis(SECOND))
            }
        }

    /** A read held for the visit-start cursor is dropped if the chat stops being visible before the cursor arrives. */
    @Test
    fun heldReadIsDroppedWhenTheChatStopsBeingVisible() =
        runBlocking {
            var calls = 0
            withMarkReadController(
                initialRow = null,
                onRead = {
                    calls += 1
                    null
                },
            ) { mounted ->
                coroutineScope {
                    val read = async { mounted.markReadUpTo(SECOND) }
                    yield()
                    mounted.appState.setAppInForeground(false, dismissRetainedVisibleConversation = false)

                    val firstRow = readCursorRow(lastReadId = null, lastReadAt = null)
                    mounted.applyAuthoritativeChatListRow(ACCOUNT_REF, firstRow)
                    read.await()
                }

                assertEquals(0, calls)
                assertNull(mounted.lastReadMessageId)
            }
        }

    /** A late visit-start cursor that makes a loaded row due wakes the deadline watchers at once. */
    @Test
    fun lateVisitStartCursorWakesDeadlineWatchers() =
        runBlocking {
            withMarkReadController(initialRow = null, onRead = { null }) { mounted ->
                assertFalse(mounted.isRetainedRowGone(SECOND))
                val revision = mounted.readAnchorRevision

                val savedRow = readCursorRow(lastReadId = SECOND, lastReadAt = 200uL)
                mounted.applyAuthoritativeChatListRow(ACCOUNT_REF, savedRow)

                assertEquals(revision + 1, mounted.readAnchorRevision)
                assertTrue(mounted.isRetainedRowGone(SECOND))
            }
        }
}
