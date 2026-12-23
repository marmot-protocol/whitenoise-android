package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.summary
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.pendingGroupEdit
import dev.ipf.whitenoise.android.state.presentedRetentionSeconds
import dev.ipf.whitenoise.android.state.updateMessageRetention
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy

/** A new disappearing-message timer is shown at once, and acts only after MDK confirmed it (#5937). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h800dp-mdpi")
class PendingDisappearingTimerTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val held = CompletableDeferred<SendSummaryFfi>()

    /** The row says the new value and that it is being saved, the group keeps the old one, and a failure undoes it. */
    @Test fun aHeldTimerIsShownAsSavingAndAFailureRestoresTheOldOne() {
        val appState = appState()
        val controller = controller(appState)
        composeRule.setContent {
            WhiteNoiseTheme {
                SettingsGroup {
                    groupDisappearingPolicyRow(
                        disappearingSecs = controller.presentedRetentionSeconds,
                        saving = controller.pendingGroupEdit?.retentionSeconds != null,
                        canEdit = true,
                        mutationsBlocked = controller.mutationInFlight,
                        onOpenPicker = {},
                    )
                }
            }
        }
        val saving = context.getString(R.string.photo_editor_saving_action)
        // The row draws its value and this note as one text.
        composeRule.onNodeWithText(saving, substring = true, useUnmergedTree = true).assertDoesNotExist()

        composeRule.runOnIdle { appState.launchMutation { controller.updateMessageRetention(DAY) } }
        await { controller.pendingGroupEdit != null }
        assertEquals(DAY, controller.presentedRetentionSeconds)
        assertEquals("nothing may expire by an unconfirmed timer", 0uL, controller.group.disappearingMessageSecs)
        composeRule.onNodeWithText(saving, substring = true, useUnmergedTree = true).assertExists()

        held.completeExceptionally(IllegalStateException("refused"))
        await { controller.pendingGroupEdit == null }
        assertEquals(0uL, controller.presentedRetentionSeconds)
        assertNotNull(controller.lastMutationError)
        composeRule.onNodeWithText(saving, substring = true, useUnmergedTree = true).assertDoesNotExist()
    }

    /** The shortcut in Chat info announces the timer that applies, and the new one only after MDK confirmed it. */
    @Test fun theShortcutAnnouncesTheConfirmedTimer() {
        val appState = appState()
        val controller = controller(appState)
        composeRule.setContent {
            WhiteNoiseTheme { GroupDetailsScreen(appState, controller, onBack = {}, onLeft = {}, onOpenSearch = {}) }
        }
        val shortcut = composeRule.onNodeWithContentDescription(context.getString(R.string.disappearing))
        composeRule.runOnIdle { appState.launchMutation { controller.updateMessageRetention(DAY) } }
        await { controller.pendingGroupEdit != null }
        shortcut.assert(hasStateDescription(context.getString(R.string.disappearing_off)))

        held.complete(summary())
        await { controller.pendingGroupEdit == null }
        assertEquals(DAY, controller.group.disappearingMessageSecs)
        shortcut.assert(!hasStateDescription(context.getString(R.string.disappearing_off)))
    }

    /** A pending timer belongs to its account and group. */
    @Test fun aPendingTimerIsNotShownElsewhere() {
        val appState = appState()
        val controller = controller(appState)
        composeRule.setContent {}
        composeRule.runOnIdle { appState.launchMutation { controller.updateMessageRetention(DAY) } }
        await { controller.pendingGroupEdit != null }
        val edits = appState.attachedChatList.pendingGroupEdits
        assertNull(edits.of(ACCOUNT_ID, "05".repeat(32)))
        assertNull(edits.of("06".repeat(32), GROUP_ID))
        held.completeExceptionally(IllegalStateException("refused"))
        await { controller.pendingGroupEdit == null }
    }

    /** Runs the main looper until [condition] holds. */
    private fun await(condition: () -> Boolean) {
        composeRule.waitUntil(5_000) {
            ShadowLooper.idleMainLooper()
            condition()
        }
        composeRule.waitForIdle()
    }

    /** An app whose engine holds every timer change until [held] ends. */
    private fun appState() =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_ID)),
            activeAccountRef = ACCOUNT_REF,
            initialMarmotRuntime = AppMarmotRuntime("pending-timer-test", HeldEngine(held)),
            marmotIoDispatcher = Dispatchers.IO,
            marmotTransferDispatcher = Dispatchers.IO,
        )

    /** A group conversation in which this account is the admin. */
    private fun controller(appState: WhiteNoiseAppState) =
        ConversationController(
            appState = appState,
            initialGroup =
                UiOtherFixtures.groupRecord(GROUP_ID, "03".repeat(32)).copy(
                    profilePresent = true,
                    name = "Garden team",
                    admins = listOf(ACCOUNT_ID),
                ),
            initialMemberSnapshot = GroupMemberSnapshot(listOf(AppGroupMemberRecordFfi(ACCOUNT_ID, ACCOUNT_REF, true))),
        )

    /** Answers only the timer change; any other native call fails as unavailable. */
    private class HeldEngine(
        private val held: CompletableDeferred<SendSummaryFfi>,
    ) : MarmotInterface by unavailable() {
        /** Waits for the held answer. */
        override suspend fun updateMessageRetention(
            accountRef: String,
            groupIdHex: String,
            disappearingMessageSecs: ULong,
        ): SendSummaryFfi = held.await()
    }

    private companion object {
        const val ACCOUNT_REF = "personal"
        const val DAY = 86_400uL
        val ACCOUNT_ID = "01" + "00".repeat(31)
        val GROUP_ID = "04" + "00".repeat(31)

        /** A native client that refuses every call this fixture does not serve. */
        fun unavailable() =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "toString" -> "HeldEngine"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> throw UnsupportedOperationException("Unused native test call: ${method.name}")
                }
            } as MarmotInterface
    }
}
