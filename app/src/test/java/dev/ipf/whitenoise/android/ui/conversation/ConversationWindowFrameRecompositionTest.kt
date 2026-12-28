package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Color
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.ConversationIdentityFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.state.ContactPictureChange
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationWindowFrame
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.contactPicturePng
import dev.ipf.whitenoise.android.state.remotePictureBlockedFor
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SECOND_MEMBER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_HEX
import dev.ipf.whitenoise.android.ui.conversation.messages.conversationSenderAvatarUrl
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberConversationSenderAvatarPicture
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** MDK replaces the frame for every read mark, draft and arrival, so only a changed part may redraw its readers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationWindowFrameRecompositionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var state: WhiteNoiseAppState
    private lateinit var controller: ConversationController
    private var senderRuns = 0
    private var headerRuns = 0
    private var composerRuns = 0
    private var senderUrl: String? = null
    private var senderBlocked = false
    private var headerTitle = ""

    /** Draws a sender picture, the header title and the send permission from an installed window. */
    @Before
    fun setUp() {
        fixture = ZeroFetchGuardFixtures.newFixture()
        state = fixture.state
        controller =
            ConversationController(
                appState = state,
                initialGroup = ZeroFetchGuardFixtures.group(pending = false, name = "Team"),
                initialMemberSnapshot = ZeroFetchGuardFixtures.membersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
            )
        controller.window.install(frame(sequence = 1uL))
        composeRule.setContent {
            SenderReader()
            HeaderReader()
            ComposerReader()
        }
        composeRule.waitForIdle()
    }

    @After
    fun tearDown() {
        controller.onCleared()
        fixture.close()
    }

    /** A read mark or draft installs a new frame whose header and pictures are the same. */
    @Test
    fun aNewRevisionAndDraftRecomposeNoReader() {
        resetRuns()
        composeRule.runOnIdle { controller.window.install(frame(sequence = 2uL)) }
        composeRule.waitForIdle()
        assertEquals("sender, header and composer runs", Triple(0, 0, 0), runs())
    }

    /** A picture that arrives late redraws the sender, not the header or the composer. */
    @Test
    fun aLateAvatarOrTitleRecomposesOnlyItsReader() {
        resetRuns()
        composeRule.runOnIdle { controller.window.install(frame(sequence = 2uL, avatarRevision = 2uL)) }
        composeRule.waitForIdle()
        assertTrue("a late avatar must reach its row", senderRuns > 0)
        assertEquals("header runs for a sender's avatar", 0, headerRuns)

        resetRuns()
        composeRule.runOnIdle {
            controller.window.install(frame(sequence = 3uL, avatarRevision = 2uL, title = "Renamed"))
        }
        composeRule.waitForIdle()
        assertEquals("Renamed", headerTitle)
        assertEquals("sender runs for a title", 0, senderRuns)
    }

    /** These checks do not come from the frame, so a frame that changes nothing cannot leave them stale. */
    @Test
    fun privatePictureBlockAndInviteChangesStayLive() {
        composeRule.runOnIdle { controller.window.install(frame(sequence = 2uL)) }
        composeRule.waitForIdle()

        val picture = ContactPictureChange.Replace(contactPicturePng(Color.RED))
        val account = checkNotNull(state.activeAccountRef)
        assertTrue(runBlocking { state.saveContactPrivateDetails(account, SENDER_HEX, "M", "", picture) { true } })
        composeRule.waitForIdle()
        assertTrue(PrivateContactAvatarLoader.isPrivate(checkNotNull(senderUrl)))

        assertEquals(false, senderBlocked)
        composeRule.runOnIdle { ZeroFetchGuardFixtures.installBlockedSender(state) }
        composeRule.waitForIdle()
        assertEquals("a blocked sender", true, senderBlocked)

        composeRule.runOnIdle {
            state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(2uL, emptyList()), accountRef = account)
        }
        composeRule.waitForIdle()
        assertEquals("an unblocked sender", false, senderBlocked)
        composeRule.runOnIdle { controller.group = controller.group.copy(pendingConfirmation = true) }
        composeRule.waitForIdle()
        assertEquals("a pending invite", true, senderBlocked)
    }

    @Composable
    private fun SenderReader() {
        val picture = rememberConversationSenderAvatarPicture(SENDER_HEX, controller, state, false, 32.dp)
        val url = conversationSenderAvatarUrl(SENDER_HEX, controller, state)
        val blocked = controller.remotePictureBlockedFor(SENDER_HEX)
        SideEffect {
            check(picture == null) { "no stored bytes exist in this test" }
            senderRuns += 1
            senderUrl = url
            senderBlocked = blocked
        }
    }

    @Composable
    private fun HeaderReader() {
        val title = conversationLiveHeaderTitle(state, controller, GroupTitleCopy.Default)
        SideEffect {
            headerRuns += 1
            headerTitle = title
        }
    }

    @Composable
    private fun ComposerReader() {
        check(controller.window.allowsSend)
        SideEffect { composerRuns += 1 }
    }

    /** How often each reader ran since the last reset. */
    private fun runs() = Triple(senderRuns, headerRuns, composerRuns)

    private fun resetRuns() {
        senderRuns = 0
        headerRuns = 0
        composerRuns = 0
    }

    /** A window built from new objects each time, with its own saved draft, the way MDK delivers one. */
    private fun frame(
        sequence: ULong,
        avatarRevision: ULong = 1uL,
        title: String = "Team",
    ): ConversationWindowFrame {
        val base = MarmotWindowTestFakes.conversationFrame(title)
        val asset =
            AvatarAssetFfi(
                target = "profile:$SENDER_HEX",
                reference = "sender-picture",
                availability = AvatarAvailabilityFfi.READY,
                acquisition = AvatarAcquisitionStateFfi.IDLE,
                contentRevision = avatarRevision,
                byteCount = 64uL,
            )
        val identity =
            ConversationIdentityFfi(
                accountIdHex = SENDER_HEX,
                displayName = "Mallory",
                avatar = SelectedAvatarFfi.Placeholder(SENDER_HEX, PresentationSourceFfi.PEER_FALLBACK),
                hasCachedProfile = true,
                avatarAsset = asset,
            )
        return base.copy(
            revision = base.revision.copy(sequence = sequence),
            header = base.header.copy(selected = base.header.selected.copy(title = PresentationTextFfi.Literal(title))),
            identities = mapOf(SENDER_HEX to identity),
            draft =
                base.draft.copy(
                    draft = SelectedMessageDraftContentFfi("group", "typed $sequence", null, emptyList(), 1L, 2L),
                ),
        )
    }
}
