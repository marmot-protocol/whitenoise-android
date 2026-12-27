package dev.ipf.whitenoise.android.ui.chats

import android.graphics.Color
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.state.ContactPictureChange
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.acceptInvite
import dev.ipf.whitenoise.android.state.contactPicturePng
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.PICTURE_URL
import dev.ipf.whitenoise.android.ui.conversation.ConversationScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Draws the lists that show a person's picture inside an unanswered invitation, without opening their profile, and
 * records the image requests. [PendingInviteAvatarFetchGuardTest] is the gate that owns the rule.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class PendingInviteListPicturesTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val native = PictureRequestRuntime()
    private val invited = InvitedProfileFixture(native = native)
    private val checks = PictureRequestChecks(composeRule, invited, native)
    private val conversation = invited.conversation()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())

    /** Releases the invitation's page, the private photo and the image loader. */
    @After
    fun tearDown() {
        scope.cancel()
        conversation.onCleared()
        invited.savePrivatePhoto(ContactPictureChange.Clear)
        invited.close()
    }

    /** The votes sheet requests a voter's picture only once the invitation is accepted. */
    @Test
    fun pollVoterPictureWaitsForTheAnswer() = assertPictureWaits(voter) { PollVotes(it) }

    /** A voice message in shared content requests its sender's picture only once the invitation is accepted. */
    @Test
    fun voiceMessageSenderPictureWaitsForTheAnswer() = assertPictureWaits(alice) { VoiceMessage(it) }

    /** A person still waiting to join requests their picture only once the reader's own invitation is accepted. */
    @Test
    fun waitingPersonPictureWaitsForTheAnswer() = assertPictureWaits(alice) { WaitingPerson(it) }

    /** The votes sheet keeps the reader's own photo of a voter. */
    @Test
    fun pollVoterKeepsThePrivatePhoto() = assertPrivatePhotoStays(voter) { PollVotes(it) }

    /** A voice message in shared content keeps the reader's own photo of its sender. */
    @Test
    fun voiceMessageSenderKeepsThePrivatePhoto() = assertPrivatePhotoStays(alice) { VoiceMessage(it) }

    /** A person still waiting to join keeps the reader's own photo of them. */
    @Test
    fun waitingPersonKeepsThePrivatePhoto() = assertPrivatePhotoStays(alice) { WaitingPerson(it) }

    /** Checks that [list] asks for no picture while it shows [person], and for theirs right after accepting. */
    private fun assertPictureWaits(
        person: SemanticsMatcher,
        list: @Composable (ConversationController) -> Unit,
    ) {
        show(person, list)
        checks.assertNone()

        composeRule.runOnIdle { scope.launch { conversation.acceptInvite(notify = false) } }
        checks.await(PICTURE_URL)
    }

    /** Checks that [list] loads the private photo of [person] from this device and asks for no picture. */
    private fun assertPrivatePhotoStays(
        person: SemanticsMatcher,
        list: @Composable (ConversationController) -> Unit,
    ) {
        invited.savePrivatePhoto(ContactPictureChange.Replace(contactPicturePng(Color.BLUE)))
        val photo = checkNotNull(invited.state.contactAvatarSource(INVITER, ACCOUNT_REF))
        assertTrue(PrivateContactAvatarLoader.isPrivate(photo))
        AvatarImageLoader.clearStoredAvatars()

        show(person, list)
        checks.settleUntil("the photo is loaded") { AvatarImageLoader.peek(photo) != null }
        checks.assertNone()
    }

    /** Draws [list] on the page of the invitation, as the app does, and waits until it shows [person]. */
    private fun show(
        person: SemanticsMatcher,
        list: @Composable (ConversationController) -> Unit,
    ) {
        composeRule.setContent {
            invited.Shell(conversation) {
                ConversationScope(conversation, ACCOUNT_REF, conversation.group.groupIdHex) { list(conversation) }
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodes(person).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private companion object {
        val voter = hasTestTag("poll-voter-$INVITER")
    }
}
