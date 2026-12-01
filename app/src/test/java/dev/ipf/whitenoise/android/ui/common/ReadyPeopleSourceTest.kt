package dev.ipf.whitenoise.android.ui.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One account's ready follows: only MDK's ready ids count, an older read never replaces a newer one, and a read that
 * started before a follow change is dropped. A failed read drops only people the account is known to have unfollowed.
 */
class ReadyPeopleSourceTest {
    @Test
    fun anUnreadSnapshotMarksNobodyReady() {
        val source = ReadyPeopleSource(ACCOUNT, SELF)

        assertEquals(ReadyPeople.None, source.people)
        assertFalse(source.people.contains(READY))
        assertFalse(source.people.contains(null))
    }

    @Test
    fun publishedIdsAreReadyExceptTheAccountItself() {
        val source = ReadyPeopleSource(ACCOUNT, SELF)

        source.publish(source.startRead(), listOf(READY, SELF))

        assertTrue(source.people.contains(READY))
        assertFalse(source.people.contains(SELF))
        assertFalse(source.people.contains(OTHER))
    }

    @Test
    fun aReadThatStartedEarlierCannotReplaceALaterAnswer() {
        val source = ReadyPeopleSource(ACCOUNT, SELF)
        val earlier = source.startRead()
        val later = source.startRead()

        source.publish(later, listOf(OTHER))
        source.publish(earlier, listOf(READY))

        assertTrue(source.people.contains(OTHER))
        assertFalse(source.people.contains(READY))
    }

    @Test
    fun aLaterReadThatFindsNobodyReadyClearsTheLabel() {
        val source = ReadyPeopleSource(ACCOUNT, SELF)
        source.publish(source.startRead(), listOf(READY))

        source.publish(source.startRead(), emptyList())

        assertEquals(ReadyPeople.None, source.people)
    }

    @Test
    fun aReadStartedBeforeAFollowChangeIsDropped() {
        var revision = 0L
        val source = ReadyPeopleSource(ACCOUNT, SELF) { revision }
        source.publish(source.startRead(), listOf(OTHER))
        val beforeUnfollow = source.startRead()

        revision++
        source.publish(beforeUnfollow, listOf(READY, OTHER))

        assertTrue(source.people.contains(OTHER))
        assertFalse(source.people.contains(READY))
        source.publish(source.startRead(), listOf(READY))
        assertTrue(source.people.contains(READY))
    }

    @Test
    fun aFailedReadAfterAnUnfollowDropsOnlyTheUnfollowedPerson() {
        var revision = 0L
        val source = ReadyPeopleSource(ACCOUNT, SELF) { revision }
        source.publish(source.startRead(), listOf(READY, OTHER))

        revision++
        source.dropUnfollowed(FollowedPeople.of(listOf(OTHER), SELF, ACCOUNT, relationshipRevision = 0L))
        assertTrue("A list read before the unfollow answers nothing", source.people.contains(READY))
        source.dropUnfollowed(FollowedPeople.of(listOf(OTHER), SELF, "someone-else", revision))
        assertTrue("Another account's list answers nothing", source.people.contains(READY))
        source.dropUnfollowed(FollowedPeople.None)
        assertTrue("An unread list answers nothing", source.people.contains(READY))

        source.dropUnfollowed(FollowedPeople.of(listOf(OTHER), SELF, ACCOUNT, revision))
        assertFalse(source.people.contains(READY))
        assertTrue(source.people.contains(OTHER))
    }

    private companion object {
        const val ACCOUNT = "alice"
        val SELF = "11".repeat(32)
        val READY = "aa".repeat(32)
        val OTHER = "bb".repeat(32)
    }
}
