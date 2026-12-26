package dev.ipf.whitenoise.android.ui.chats

import android.graphics.Color
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.PollOptionResultFfi
import dev.ipf.marmotkit.PollProjectionFfi
import dev.ipf.marmotkit.PollTypeFfi
import dev.ipf.marmotkit.PollVoteFfi
import dev.ipf.marmotkit.PollVotePageFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ContactPictureChange
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.acceptInvite
import dev.ipf.whitenoise.android.state.contactPicturePng
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.PICTURE_URL
import dev.ipf.whitenoise.android.ui.conversation.PollMessageActionOwner
import dev.ipf.whitenoise.android.ui.conversation.PollVotesSheet
import dev.ipf.whitenoise.android.ui.group.GroupPendingInvite
import dev.ipf.whitenoise.android.ui.group.GroupPendingInviteRow
import dev.ipf.whitenoise.android.ui.medialibrary.SharedMediaRow
import dev.ipf.whitenoise.android.ui.medialibrary.VoiceLibraryRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.reflect.Proxy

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
    private val invited = InvitedProfileFixture(runtime = AppMarmotRuntime("poll-votes", pollVotes()))
    private val conversation = invited.conversation()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())

    /** Releases the invitation's page, the private photo and the image loader. */
    @After
    fun tearDown() {
        scope.cancel()
        conversation.onCleared()
        savePrivatePhoto(ContactPictureChange.Clear)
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
        assertEquals(emptyList<String>(), invited.requests.toList())

        composeRule.runOnIdle { scope.launch { conversation.acceptInvite(notify = false) } }
        repeat(20) { if (invited.requests.isEmpty()) settle() }
        assertEquals(setOf(PICTURE_URL), invited.requests.toSet())
    }

    /** Checks that [list] loads the private photo of [person] from this device and asks for no picture. */
    private fun assertPrivatePhotoStays(
        person: SemanticsMatcher,
        list: @Composable (ConversationController) -> Unit,
    ) {
        savePrivatePhoto(ContactPictureChange.Replace(contactPicturePng(Color.BLUE)))
        val photo = checkNotNull(invited.state.contactAvatarSource(INVITER, ACCOUNT_REF))
        assertTrue(PrivateContactAvatarLoader.isPrivate(photo))
        AvatarImageLoader.clearStoredAvatars()

        show(person, list)
        repeat(20) { if (AvatarImageLoader.peek(photo) == null) settle() }
        assertNotNull(AvatarImageLoader.peek(photo))
        assertEquals(emptyList<String>(), invited.requests.toList())
    }

    /** Draws [list] for the invitation and waits until it shows [person]. */
    private fun show(
        person: SemanticsMatcher,
        list: @Composable (ConversationController) -> Unit,
    ) {
        composeRule.setContent { invited.Shell(conversation) { list(conversation) } }
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodes(person).fetchSemanticsNodes().isNotEmpty()
        }
        settle()
    }

    /** The sheet behind View votes, with one vote from the inviter. */
    @Composable
    @Suppress("FunctionNaming")
    private fun PollVotes(page: ConversationController) =
        PollVotesSheet(
            poll =
                PollProjectionFfi(
                    question = "Lunch?",
                    options = listOf(PollOptionResultFfi(OPTION, "Soup", 1uL)),
                    pollType = PollTypeFfi.SINGLE_CHOICE,
                    participants = 1uL,
                    localSelection = emptyList(),
                    creator = INVITER,
                    endsAt = null,
                    open = true,
                ),
            owner = PollMessageActionOwner(ACCOUNT_REF, GROUP, MESSAGE),
            controller = page,
            appState = invited.state,
            onDismissRequest = {},
        )

    /** A voice message from the inviter, as shared content lists it. */
    @Composable
    @Suppress("FunctionNaming")
    private fun VoiceMessage(page: ConversationController) =
        VoiceLibraryRow(
            row =
                SharedMediaRow(
                    messageIdHex = MESSAGE,
                    attachmentIndex = 0,
                    reference =
                        MediaDownloadIntegrationFixture
                            .reference(0)
                            .copy(mediaType = "audio/ogg", fileName = "note.ogg"),
                    mine = false,
                    recordedAt = 1uL,
                    sender = INVITER,
                ),
            controller = page,
            appState = invited.state,
            onJumpToMessage = {},
        )

    /** A person the reader invited to this group during an earlier membership, who has not joined yet. */
    @Composable
    @Suppress("FunctionNaming")
    private fun WaitingPerson(page: ConversationController) =
        GroupPendingInviteRow(
            appState = invited.state,
            invite = GroupPendingInvite(INVITER, queued = true),
            controller = page,
            onCopy = {},
            onCancel = {},
        )

    /** Applies [change] to the reader's own photo of the inviter. */
    private fun savePrivatePhoto(change: ContactPictureChange) {
        invited.state.contactPictureStore.save(ACCOUNT_REF, INVITER, "", "", change) { true }
    }

    /** A runtime that answers only the poll's votes, so any other read fails as it does without one. */
    private fun pollVotes(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "pollVotes" -> PollVotePageFfi(listOf(PollVoteFfi(INVITER, listOf(OPTION), 1uL)), false)
                "toString" -> "PollVotes"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> throw IllegalArgumentException("Marmot is not initialized")
            }
        } as MarmotInterface

    /** Lets image loads that already started reach the recorder. */
    private fun settle() {
        repeat(5) {
            composeRule.waitForIdle()
            Thread.sleep(30L)
        }
        composeRule.waitForIdle()
    }

    private companion object {
        const val OPTION = "soup"
        val MESSAGE = "55".repeat(32)
        val voter = hasTestTag("poll-voter-$INVITER")
        val alice = hasText("Alice")
    }
}
