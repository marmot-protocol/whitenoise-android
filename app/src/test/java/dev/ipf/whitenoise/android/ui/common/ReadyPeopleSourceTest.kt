package dev.ipf.whitenoise.android.ui.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One account's ready follows: only MDK's ready ids count, an older read never replaces a newer one, and a read that
 * started before a follow change is dropped.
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

    private companion object {
        const val ACCOUNT = "alice"
        val SELF = "11".repeat(32)
        val READY = "aa".repeat(32)
        val OTHER = "bb".repeat(32)
    }
}
