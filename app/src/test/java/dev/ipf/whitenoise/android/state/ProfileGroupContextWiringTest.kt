package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.mainSourceFile
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.PREVIOUS_REF
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.TARGET_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.TARGET_REF
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.appState
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.controller
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.native
import dev.ipf.whitenoise.android.ui.conversation.messages.openSenderProfile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/**
 * The conversation controller is the only entry point that knows which account, group and member a
 * profile was opened from (#4892), so the context must come from it rather than a global selection.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ProfileGroupContextWiringTest {
    /**
     * A conversation opened before its account switch keeps its own account (#586). The context must
     * pin that account, not the still-active previous one, and fold the selected member to stored hex.
     */
    @Test
    fun groupControllerCarriesItsBoundAccountAndTheSelectedMember() =
        runBlocking {
            val state = appState(native { _, _ -> null })
            val controller = controller(state)
            assertEquals(PREVIOUS_REF, state.activeAccountRef)
            assertEquals(TARGET_REF, controller.boundAccountRef)

            val context =
                checkNotNull(controller.profileGroupContextFor(TARGET_ID.uppercase(Locale.ROOT)))

            assertEquals(ProfileGroupContext(TARGET_REF, GROUP_ID, TARGET_ID), context)
            assertNotEquals(state.activeAccountRef, context.accountRef)
        }

    /** A direct message has no membership to describe, so its profile stays ordinary. */
    @Test
    fun directMessageControllerCarriesNoGroupContext() {
        val state = appState(native { _, _ -> null })
        val controller =
            ConversationController(
                appState = state,
                initialGroup = StateRecords.groupRecord(GROUP_ID, "nostr-$GROUP_ID"),
                initialIsDm = true,
            )
        assertTrue(controller.isDm)
        assertNull(controller.profileGroupContextFor(TARGET_ID))
    }

    /** Every sender avatar, sender name and Open profile action reaches the sheet through one helper. */
    @Test
    fun senderProfileEntryCarriesTheGroupMemberContext() =
        runBlocking {
            val state = appState(native { _, _ -> null })
            val controller = controller(state)

            state.profiles.npubs.put(TARGET_ID, "npub-$TARGET_ID")
            state.openSenderProfile(controller, TARGET_ID)

            assertEquals(state.npub(TARGET_ID), state.pendingProfileNpub)
            assertEquals(
                ProfileGroupContext(TARGET_REF, GROUP_ID, TARGET_ID),
                state.pendingProfileGroupContext,
            )
        }

    /** The same sender tap in a direct message opens the ordinary profile it did before. */
    @Test
    fun senderProfileEntryInADirectMessageCarriesNoGroupContext() {
        val state = appState(native { _, _ -> null })
        val controller =
            ConversationController(
                appState = state,
                initialGroup = StateRecords.groupRecord(GROUP_ID, "nostr-$GROUP_ID"),
                initialIsDm = true,
            )

        state.profiles.npubs.put(TARGET_ID, "npub-$TARGET_ID")
        state.openSenderProfile(controller, TARGET_ID)

        assertEquals(state.npub(TARGET_ID), state.pendingProfileNpub)
        assertNull(state.pendingProfileGroupContext)
    }

    /** Sender taps must retain upstream's off-main, latest-wins identity presentation boundary. */
    @Test
    fun senderProfileUsesAsyncIdentityResolution() {
        val source = mainSourceFile("ui/conversation/messages/SenderProfile.kt").readText()
        assertTrue(source.contains("openAccountProfileWith(senderHex)"))
        assertTrue(source.contains("presentProfileInGroup(npub, groupContext)"))
        assertFalse(source.contains("npub(senderHex)"))
    }
}
