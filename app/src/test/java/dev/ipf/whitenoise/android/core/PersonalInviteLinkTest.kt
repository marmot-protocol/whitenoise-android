package dev.ipf.whitenoise.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalInviteLinkTest {
    @Test
    fun personalInviteParsesAsPublicProfile() {
        val url = PersonalInviteLink.url(NPUB)

        assertEquals("$LANDING#$NPUB", url)
        assertEquals(NPUB, PersonalInviteLink.npub(checkNotNull(url)))
        assertEquals(ProfileLink(NPUB), ProfileLink.parse(url))
    }

    @Test
    fun browserFallbackIsTheSamePersonalInviteAndRejectsAnInvalidKey() {
        val fallback = "whitenoise://profile/$NPUB?from=invite"
        val damaged = fallback.replace(NPUB, NPUB.dropLast(1) + "q")

        assertTrue(PersonalInviteLink.isInviteUrl(" $fallback "))
        assertEquals(NPUB, PersonalInviteLink.npub(" $fallback "))
        assertEquals(ProfileLink(NPUB), ProfileLink.parse(fallback))
        listOf(damaged, "$fallback&extra=1", "$fallback#extra").forEach { invalid ->
            assertTrue(PersonalInviteLink.isInviteUrl(invalid))
            assertNull(ProfileLink.parse(invalid))
        }
        assertEquals(ProfileLink(NPUB), ProfileLink.parse(fallback.replace("invite", "qr")))
    }

    @Test
    fun httpAppLinkOpensTheSameProfileWithoutChangingTheSharedUrl() {
        val http = LANDING.replace("https://", "http://")

        assertTrue(PersonalInviteLink.isInviteUrl("$http#$NPUB"))
        assertEquals(ProfileLink(NPUB), ProfileLink.parse("$http#$NPUB"))
        assertEquals("$LANDING#$NPUB", PersonalInviteLink.url(NPUB))
        assertNull(ProfileLink.parse("$http?extra=1#$NPUB"))
        assertNull(ProfileLink.parse("http://elsewhere.example/invite#$NPUB"))
    }

    @Test
    fun otherOriginsAndAmbiguousOrInvalidInvitePayloadsAreRejected() {
        listOf(
            LANDING,
            "$LANDING#",
            "$LANDING#${NPUB.dropLast(1)}q",
            "$LANDING#${NPUB.uppercase()}",
            "$LANDING#$NPUB%20",
            "$LANDING#$NPUB#$NPUB",
            "$LANDING?key=$NPUB",
            "$LANDING?extra=1#$NPUB",
            "$LANDING/#$NPUB",
            "https://www.whitenoise.chat:443/invite#$NPUB",
            "https://www.whitenoise.chat@elsewhere.example/invite#$NPUB",
            "https://elsewhere.example/invite#$NPUB",
            "https://whitenoise.chat/invite#$NPUB",
        ).forEach { raw ->
            assertNull(raw, PersonalInviteLink.npub(raw))
            assertNull(raw, ProfileLink.parse(raw))
        }
        assertNull(PersonalInviteLink.url(NPUB.dropLast(1) + "q"))
    }

    private companion object {
        const val LANDING = "https://www.whitenoise.chat/invite"
        const val NPUB = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
    }
}
