package dev.ipf.whitenoise.android.ui.common

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowedPeopleTest {
    @Test
    fun matchesFollowedKeysAndNeverTheAccountItself() {
        val own = "d".repeat(64)
        val ada = "a".repeat(64)
        val people = FollowedPeople.of(listOf(ada, own), ownAccountIdHex = own)

        assertTrue(people.contains(ada))
        assertFalse(people.contains(own))
        assertFalse(people.contains(null))
        assertFalse(people.contains("b".repeat(64)))
        assertEquals(people, FollowedPeople.of(listOf(ada), ownAccountIdHex = own))
    }

    @Test
    fun anEmptyListIsTheUnknownState() {
        val own = "d".repeat(64)

        assertSame(FollowedPeople.None, FollowedPeople.of(emptyList(), ownAccountIdHex = null))
        assertSame(FollowedPeople.None, FollowedPeople.of(listOf(own), ownAccountIdHex = own))
    }

    /** Only a list read for the asking account answers, and a read empty list answers "not followed". */
    @Test
    fun answersFollowStateOnlyForTheAccountItWasReadFor() {
        val ada = "a".repeat(64)
        val people = FollowedPeople.of(listOf(ada), ownAccountIdHex = null, accountRef = "alice")
        val nobody = FollowedPeople.of(emptyList(), ownAccountIdHex = null, accountRef = "alice")

        assertEquals(true, people.followingOrNull("alice", ada.uppercase()))
        assertEquals(false, people.followingOrNull("alice", "b".repeat(64)))
        assertEquals(false, nobody.followingOrNull("alice", ada))
        assertNull(people.followingOrNull("bob", ada))
        assertNull(people.followingOrNull(null, ada))
        assertNull(people.followingOrNull("alice", null))
        assertNull(FollowedPeople.None.followingOrNull("alice", ada))
        assertNotEquals(people, FollowedPeople.of(listOf(ada), ownAccountIdHex = null, accountRef = "bob"))
    }

    @Test
    fun badgeScalesWithTheAvatarWithinItsBounds() {
        assertEquals(20f, followedPersonBadgeSize(48.dp).value, 0.01f)
        assertEquals(12f, followedPersonBadgeSize(24.dp).value, 0.01f)
        assertEquals(12.5f, followedPersonBadgeSize(30.dp).value, 0.01f)
        assertEquals(28f, followedPersonBadgeSize(152.dp).value, 0.01f)
    }
}
