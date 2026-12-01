package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.marmotkit.FollowAvailabilityRefreshPhaseFfi
import dev.ipf.whitenoise.android.ui.common.ReadyPeople
import dev.ipf.whitenoise.android.ui.common.ReadyPeopleSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The People you follow check shares what it reads with the account's Ready to chat labels. */
internal class FriendsOnMarmotReadyPeopleTest : FriendsOnMarmotDiscoveryFixture() {
    @Test
    fun aCheckMarksOnlyReadyFollowsAndUpdatesAfterItsRefresh() =
        runTest {
            val reader =
                FakeReader(
                    listOf(
                        row(1, READY, checkedAt = 1uL),
                        row(2, NOT_FOUND, checkedAt = 1uL),
                        row(3, UNKNOWN, checkedAt = null),
                    ),
                )
            reader.onRefresh = {
                val checked = now()
                reader.rows =
                    reader.rows.map { if (it.state == UNKNOWN) it.copy(state = READY, checkedAt = checked) else it }
                status(FollowAvailabilityRefreshPhaseFfi.COMPLETE)
            }
            val source = ReadyPeopleSource("account", ownAccountIdHex = null)
            val discovery = discovery(reader, readyPeople = source)

            discovery.start()
            advanceUntilIdle()

            assertTrue(source.people.contains(hex(1)))
            assertFalse(source.people.contains(hex(2)))
            assertTrue(source.people.contains(hex(3)))
        }

    @Test
    fun aReadFinishingAfterTheVisitStopsMarksNobody() =
        runTest {
            val held = CompletableDeferred<Unit>()
            val reader = FakeReader(listOf(row(1, READY, checkedAt = 1uL)))
            reader.onPage = { rows ->
                held.await()
                rows
            }
            val source = ReadyPeopleSource("account", ownAccountIdHex = null)
            val discovery = discovery(reader, readyPeople = source)

            discovery.start()
            runCurrent()
            discovery.stop()
            held.complete(Unit)
            advanceUntilIdle()

            assertEquals(ReadyPeople.None, source.people)
        }
}
