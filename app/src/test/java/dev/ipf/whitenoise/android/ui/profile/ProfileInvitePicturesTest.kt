package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.state.ContactPictureReference
import dev.ipf.whitenoise.android.state.PendingProfileSheet
import dev.ipf.whitenoise.android.state.ProfileInviteContext
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture
import dev.ipf.whitenoise.android.ui.common.HoldInvitePictures
import dev.ipf.whitenoise.android.ui.common.InvitePictureHold
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What a profile may load while the invitation it was opened from is unanswered, and for whom. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProfileInvitePicturesTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val fixture = InvitedProfileFixture()
    private val invite =
        ProfileInviteContext(InvitedProfileFixture.ACCOUNT_REF, InvitedProfileFixture.GROUP, withheldAtOpening = true)
    private val opened = mutableStateOf<Pair<ProfileInviteContext?, String>?>(null)
    private var shown: Sources? = null
    private val privatePhoto =
        PrivateContactAvatarLoader.source(
            ContactPictureReference("a".repeat(64), "b".repeat(64), "${"c".repeat(36)}.png"),
            InvitedProfileFixture.PICTURE_URL,
        )

    /** Draws the sources of whichever profile a test opens. */
    @Before
    fun setUp() =
        composeRule.setContent {
            val (origin, person) = opened.value ?: return@setContent
            HoldInvitePictures(fixture.state, conversation = null, origin, person) {
                val sources =
                    Sources(
                        published = heldProfilePicture(InvitedProfileFixture.PICTURE_URL),
                        private = heldProfilePicture(privatePhoto),
                        banner = heldProfileBanner(InvitedProfileFixture.BANNER_URL),
                        followedContact = profileNip05Contact(self = false, followed = true),
                        selfContact = profileNip05Contact(self = true, followed = null),
                        unknownContact = profileNip05Contact(self = false, followed = null),
                    )
                SideEffect { shown = sources }
            }
        }

    /** Restores the process-wide image loader. */
    @After
    fun tearDown() = fixture.close()

    /** Published images and a followed person's automatic address check wait, a private photo on the device stays. */
    @Test
    fun unansweredInvitationAllowsOnlyThePrivatePhoto() {
        val shown = sourcesShown(invite, InvitedProfileFixture.INVITER)

        assertNull(shown.published)
        assertEquals(PrivateContactAvatarLoader.withoutPublishedFallback(privatePhoto), shown.private)
        assertNull(shown.banner)
        assertEquals(false, shown.followedContact)
        assertEquals(true, shown.selfContact)
        assertNull(shown.unknownContact)
    }

    /** A profile opened from anywhere else, and the user's own profile, keep every source. */
    @Test
    fun otherProfilesKeepTheirSources() {
        val own = InvitedProfileFixture.ACCOUNT
        listOf(null to InvitedProfileFixture.INVITER, invite to own).forEach { (origin, person) ->
            val shown = sourcesShown(origin, person)

            assertEquals(InvitedProfileFixture.PICTURE_URL, shown.published)
            assertEquals(privatePhoto, shown.private)
            assertEquals(InvitedProfileFixture.BANNER_URL, shown.banner)
            assertEquals(true, shown.followedContact)
        }
    }

    /** The hold covers its person in any spelling, nobody else, and everyone until that person's key is known. */
    @Test
    fun holdCoversItsPersonOnly() {
        val hold = InvitePictureHold(invite, InvitedProfileFixture.INVITER, PendingProfileSheet())

        assertTrue(hold.covers(InvitedProfileFixture.INVITER.uppercase()))
        assertFalse(hold.covers(InvitedProfileFixture.OTHER_MEMBER))
        assertFalse(hold.covers(null))
        assertTrue(hold.copy(personHex = null).covers(InvitedProfileFixture.OTHER_MEMBER))
    }

    /** What [person]'s profile may use when it was opened from [origin]. */
    private fun sourcesShown(
        origin: ProfileInviteContext?,
        person: String,
    ): Sources {
        composeRule.runOnIdle { opened.value = origin to person }
        composeRule.waitForIdle()
        return checkNotNull(shown)
    }

    /** One profile's allowed image sources and whether its address may be checked on open. */
    private data class Sources(
        val published: String?,
        val private: String?,
        val banner: String?,
        val followedContact: Boolean?,
        val selfContact: Boolean?,
        val unknownContact: Boolean?,
    )
}
