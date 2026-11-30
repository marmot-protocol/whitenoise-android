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

    /**
     * Only a list read for the asking account under the current relationship revision answers, and a read empty list
     * answers "not followed".
     */
    @Test
    fun answersFollowStateOnlyForTheAccountAndRevisionItWasReadFor() {
        val ada = "a".repeat(64)
        val people = FollowedPeople.of(listOf(ada), null, "alice", relationshipRevision = 3L)
        val nobody = FollowedPeople.of(emptyList(), null, "alice", relationshipRevision = 3L)

        assertEquals(true, people.followingOrNull("alice", 3L, ada.uppercase()))
        assertEquals(false, people.followingOrNull("alice", 3L, "b".repeat(64)))
        assertEquals(false, nobody.followingOrNull("alice", 3L, ada))
        // A follow change after the read started makes the list stale until it is read again.
        assertNull(nobody.followingOrNull("alice", 4L, ada))
        assertNull(FollowedPeople.of(listOf(ada), null, "alice").followingOrNull("alice", 3L, ada))
        assertNull(people.followingOrNull("bob", 3L, ada))
        assertNull(people.followingOrNull(null, 3L, ada))
        assertNull(people.followingOrNull("alice", 3L, null))
        assertNull(FollowedPeople.None.followingOrNull("alice", 3L, ada))
        assertNotEquals(people, FollowedPeople.of(listOf(ada), ownAccountIdHex = null, accountRef = "bob"))
        assertNotEquals(people, FollowedPeople.of(listOf(ada), null, "alice", relationshipRevision = 4L))
    }

    @Test
    fun badgeScalesWithTheAvatarWithinItsBounds() {
        assertEquals(20f, followedPersonBadgeSize(48.dp).value, 0.01f)
        assertEquals(12f, followedPersonBadgeSize(24.dp).value, 0.01f)
        assertEquals(12.5f, followedPersonBadgeSize(30.dp).value, 0.01f)
        assertEquals(28f, followedPersonBadgeSize(152.dp).value, 0.01f)
    }
}
