package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.ui.conversation.conversationLiveHeaderTitle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The header keeps a saved name while the conversation window still has the title from before it (#5937). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class SavedNameHeaderTest {
    private val appState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext<Context>(),
            draftStore = DraftStore(StateBMemoryDrafts()),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts = listOf(stateBAccount("personal", ACCOUNT_ID)),
            activeAccountRef = "personal",
        )

    /** An old frame before and after the save changes nothing, and a later name of someone else is shown. */
    @Test
    fun theOldNameDoesNotReturnAfterTheSave() =
        runTest {
            val conversation = conversation(OLD)
            conversation.installTitle(OLD)
            assertTrue(conversation.updateGroupProfile(NEW, ""))
            assertEquals(NEW, header(conversation))
            conversation.installTitle(OLD)
            assertEquals(NEW, header(conversation))

            conversation.installTitle(NEW)
            assertEquals(NEW, header(conversation))
            conversation.installTitle(OLD)
            assertEquals("someone changed it back later", OLD, header(conversation))
        }

    /** Of two saves in a row, a frame with the first name does not replace the second one. */
    @Test
    fun aFrameBetweenTwoSavesIsStillOld() =
        runTest {
            val conversation = conversation(OLD)
            conversation.installTitle(OLD)
            assertTrue(conversation.updateGroupProfile("First", ""))
            assertTrue(conversation.updateGroupProfile(NEW, ""))
            conversation.installTitle("First")
            assertEquals(NEW, header(conversation))
        }

    /** The conversation can be opened again before its window caught up. */
    @Test
    fun theNameIsKeptOnAnotherVisit() =
        runTest {
            val first = conversation(OLD)
            first.installTitle(OLD)
            assertTrue(first.updateGroupProfile(NEW, ""))
            val second = conversation(NEW)
            second.installTitle(OLD)
            assertEquals(NEW, header(second))
        }

    /** A window opened after the save is right, also when the group has its old name again. */
    @Test
    fun aWindowOpenedAfterTheSaveIsBelieved() =
        runTest {
            val conversation = conversation(OLD)
            conversation.installTitle(OLD)
            assertTrue(conversation.updateGroupProfile(NEW, ""))
            conversation.window.savedNameAtOpen = conversation.savedGroupName
            assertEquals("the old window is still shown while the new one opens", NEW, header(conversation))
            conversation.installTitle(OLD)
            assertEquals(OLD, header(conversation))
        }

    /** The title the conversation's top bar shows. */
    private fun header(of: ConversationController) = conversationLiveHeaderTitle(appState, of, GroupTitleCopy.Default)

    /** Delivers a window frame whose prepared title is [name]. */
    private fun ConversationController.installTitle(name: String) {
        installWindowFrame(windowFrameTitled(PresentationTextFfi.Literal(name)))
    }

    /** A conversation on the group, called [name], whose profile commits succeed. */
    private fun conversation(name: String) =
        ConversationController(
            appState = appState,
            initialGroup =
                stateBGroupRecord().copy(
                    groupIdHex = "04".repeat(32),
                    profilePresent = true,
                    name = name,
                    admins = listOf(ACCOUNT_ID),
                    relays = emptyList(),
                    nostrGroupIdHex = "03".repeat(32),
                ),
            groupProfileUpdater = { _, _, _, _ -> },
        )

    private companion object {
        const val OLD = "Weekend plans"
        const val NEW = "Saturday hike"
        val ACCOUNT_ID = "01" + "00".repeat(31)
    }
}
