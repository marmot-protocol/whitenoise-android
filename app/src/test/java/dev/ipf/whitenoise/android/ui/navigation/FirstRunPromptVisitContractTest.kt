package dev.ipf.whitenoise.android.ui.navigation

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.hardware.Sensor
import android.hardware.SensorManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.WhiteNoiseUrls
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.share.ShareRequest
import dev.ipf.whitenoise.android.state.AgentPromptAction
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.publishNpubPresentation
import dev.ipf.whitenoise.android.state.replaceActiveAccountForTest
import dev.ipf.whitenoise.android.ui.chats.WelcomeAction
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
import dev.ipf.whitenoise.android.ui.qr.resetFlipToShowQrSensorCacheForTest
import dev.ipf.whitenoise.android.ui.share.SHARE_CHAT_PICKER_SCREEN_TEST_TAG
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor
import kotlin.math.cos
import kotlin.math.sin

/**
 * A Copy or Share tap that created the account belongs to the one AI agents visit first start opens for it. Each
 * test leaves that visit before the key is known, lets the key arrive, opens the page again and expects silence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class FirstRunPromptVisitContractTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Asserts every route audit this test drove found a well-formed stack and a matching saved section. */
    @get:Rule
    val routeAudit = ShellRouteAuditRule()
    private val app = MountedContractApp(composeRule)
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    /** Starts every test with nothing copied and one other app that accepts text, so a share sheet could open. */
    @Before fun prepareOutlets() {
        clipboard.clearPrimaryClip()
        val target =
            ActivityInfo().apply {
                applicationInfo = ApplicationInfo().apply { packageName = "test.share.target" }
                packageName = "test.share.target"
                name = "test.share.target.ShareActivity"
                exported = true
            }
        shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_SEND).setType("text/plain"),
            ResolveInfo().apply { activityInfo = target },
        )
    }

    /** The toolbar arrow returns to Chats, as from the other first-start rows, and ends the visit. */
    @Test fun theToolbarArrowReturnsToChatsAndForgetsTheCopy() =
        leavingForgets(AgentPromptAction.Copy) { _, holder ->
            composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
            app.settle()
            assertEquals(MainSection.Chats.name, holder.sectionState.sectionName)
        }

    /** System Back returns to Chats too, and ends the visit. */
    @Test fun systemBackReturnsToChatsAndForgetsTheShare() =
        leavingForgets(AgentPromptAction.Share) { _, holder ->
            app.systemBack()
            assertEquals(MainSection.Chats.name, holder.sectionState.sectionName)
        }

    /** A route the app opens by itself, as a notification does, ends the visit like Back. */
    @Test fun anotherRouteForgetsTheCopy() =
        leavingForgets(AgentPromptAction.Copy) { _, holder ->
            composeRule.runOnIdle { holder.restoreSection(MainSection.Settings, SettingsDetail.Relays) }
            app.settle()
        }

    /** Locking the app ends the visit, although unlocking shows the page again. */
    @Test fun theLockForgetsTheShare() =
        leavingForgets(AgentPromptAction.Share) { state, _ ->
            app.lock(state)
            app.unlock(state)
        }

    /** Starting to sign out ends the visit, even when signing out does not finish. */
    @Test fun signingOutForgetsTheCopy() =
        leavingForgets(AgentPromptAction.Copy) { state, _ ->
            composeRule.runOnIdle { state.signOutInProgress = true }
            app.settle()
            composeRule.runOnIdle { state.signOutInProgress = false }
            app.settle()
        }

    /** Another account ends the visit, and coming back to the created account does not revive it. */
    @Test fun anAccountSwitchForgetsTheShare() =
        leavingForgets(AgentPromptAction.Share) { state, _ ->
            composeRule.runOnIdle { state.replaceActiveAccountForTest("another-account") }
            app.settle()
            composeRule.runOnIdle { state.replaceActiveAccountForTest(ConversationTimelineTestIds.ACCOUNT_REF) }
            app.settle()
        }

    /** A text shared from another app opens the chat picker over AI agents, which ends the visit. */
    @Test fun anIncomingShareForgetsTheCopy() = incomingShareForgets(AgentPromptAction.Copy)

    /** The picker for an incoming share never gets a share sheet over it. */
    @Test fun anIncomingShareForgetsTheShare() = incomingShareForgets(AgentPromptAction.Share)

    /** A tap that finishes its account under an open picker is dropped too, not kept until the picker closes. */
    @Test fun aTapQueuedUnderAnIncomingShareIsForgotten() {
        val fixture = createdAccount()
        val setup = fixture.appState.firstRunChats
        app.withMountedApp(fixture) { _, holder ->
            openPicker(holder)
            composeRule.runOnIdle { setup.queue(WelcomeAction.ConnectAgent.name, prompt = AgentPromptAction.Copy) }
            app.settle()
            closePicker(holder)
            app.awaitCondition { app.shown(COPY_TAG) }
            resolveKey(fixture.appState)
            assertNull("nothing may be copied after the picker closes", copied())
        }
    }

    /** Turning the phone over shows the profile QR above AI agents, which ends the visit. */
    @Test fun flippingToTheQrForgetsTheCopy() {
        val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val gravity = ShadowSensor.newInstance(Sensor.TYPE_GRAVITY)
        shadowOf(sensors).addSensor(gravity)
        resetFlipToShowQrSensorCacheForTest()
        firstVisit(AgentPromptAction.Copy) { state, _ ->
            composeRule.runOnIdle { state.swipePreferences.setFlipToShowQr(true) }
            app.settle()
            flip(sensors, gravity)
            app.settle()
            assertTrue("the QR must cover AI agents", app.shown("share_connect.screen"))
            resolveKey(state)
            assertNull("nothing may be copied under the QR", copied())
            app.systemBack()
            assertFalse("Back must close the QR", app.shown("share_connect.screen"))
            assertTrue("closing the QR shows AI agents again", app.shown(COPY_TAG))
            assertNull("nothing may be copied after the QR closes", copied())
        }
        resetFlipToShowQrSensorCacheForTest()
    }

    /** A notification that replaces AI agents before the page is first drawn ends the visit too. */
    @Test fun aRouteReplacedBeforeThePageIsDrawnForgetsTheCopy() {
        val fixture = createdAccount()
        app.withMountedApp(fixture) { _, holder ->
            openVisitByFrames(fixture.appState, AgentPromptAction.Copy)
            assertFalse("AI agents must not be drawn yet", app.shown(COPY_TAG))
            replaceWithChat(holder)
            resolveKey(fixture.appState)
            composeRule.runOnIdle { holder.closeForTest() }
            reopen(holder)
            assertNull("nothing may be copied after another route replaced the visit", copied())
        }
    }

    /** A key that is already known does not copy before the page had its first frame. */
    @Test fun aKnownKeyWaitsForTheFirstFrameBeforeCopying() = knownKeyForgets(AgentPromptAction.Copy)

    /** A key that is already known does not open a share sheet before the page had its first frame. */
    @Test fun aKnownKeyWaitsForTheFirstFrameBeforeSharing() = knownKeyForgets(AgentPromptAction.Share)

    /** One frame after the page composes, a key that is already known finishes the tap. */
    @Test fun aKnownKeyCopiesOnTheSecondFrame() {
        val fixture = createdAccount()
        app.withMountedApp(fixture) { _, _ ->
            resolveKey(fixture.appState)
            openVisitByFrames(fixture.appState, AgentPromptAction.Copy)
            val copies =
                List(2) {
                    composeRule.mainClock.advanceTimeByFrame()
                    copied() != null
                }
            assertEquals("copied after the page's first and second frame", listOf(false, true), copies)
            composeRule.mainClock.autoAdvance = true
        }
    }

    /** Staying on the page finishes the tap once the key is known, and a later visit does not repeat it. */
    @Test fun stayingCopiesOnce() =
        firstVisit(AgentPromptAction.Copy) { state, holder ->
            resolveKey(state)
            val guide = WhiteNoiseUrls.AGENT_SETUP_GUIDE_RAW
            assertEquals(context.getString(R.string.ai_agents_setup_prompt, NPUB, guide), copied())
            app.systemBack()
            clipboard.clearPrimaryClip()
            reopen(holder)
            assertNull(copied())
        }

    /** Ends the first visit with [leave] while the key is unknown and expects no trace of [tap] afterwards. */
    private fun leavingForgets(
        tap: AgentPromptAction,
        leave: (WhiteNoiseAppState, MainShellStateHolder) -> Unit,
    ) = firstVisit(tap) { state, holder ->
        leave(state, holder)
        resolveKey(state)
        reopen(holder)
        assertNull("nothing may be copied after leaving", copied())
        assertNull("no share sheet may open after leaving", shadowOf(context).nextStartedActivity)
    }

    /** Opens the incoming share picker over the visit and lets the key arrive under it and after it closes. */
    private fun incomingShareForgets(tap: AgentPromptAction) =
        firstVisit(tap) { state, holder ->
            openPicker(holder)
            resolveKey(state)
            assertNull("nothing may be copied under the picker", copied())
            assertNull("no share sheet may open over the picker", shadowOf(context).nextStartedActivity)
            closePicker(holder)
            assertTrue("closing the picker shows AI agents again", app.shown(COPY_TAG))
            assertNull("nothing may be copied after the picker closes", copied())
            assertNull("no share sheet may open after the picker closes", shadowOf(context).nextStartedActivity)
        }

    /** Replaces the visit right after its page composes with a known key, one frame before [tap] may run. */
    private fun knownKeyForgets(tap: AgentPromptAction) {
        val fixture = createdAccount()
        val state = fixture.appState
        app.withMountedApp(fixture) { _, holder ->
            resolveKey(state)
            shadowOf(context).clearNextStartedActivities()
            openVisitByFrames(state, tap)
            composeRule.mainClock.advanceTimeByFrame()
            replaceWithChat(holder)
            assertNull("nothing may be copied for a replaced page", copied())
            assertNull("no share sheet may open for a replaced page", shadowOf(context).nextStartedActivity)
        }
    }

    /** Shows the picker for a finished import, as sharing text into the app does. */
    private fun openPicker(holder: MainShellStateHolder) {
        val payload = SharePayload("Shared text", emptyList(), "text/plain", importReady = true)
        composeRule.runOnIdle { holder.pendingShareRequest.value = ShareRequest(payload, null, SHARE_ID) }
        app.awaitCondition { app.shown(SHARE_CHAT_PICKER_SCREEN_TEST_TAG) }
        app.settle()
    }

    /** Closes the picker the way dismissing it does. */
    private fun closePicker(holder: MainShellStateHolder) {
        composeRule.runOnIdle { holder.clearPendingShareRequest(SHARE_ID) }
        app.awaitCondition { !app.shown(SHARE_CHAT_PICKER_SCREEN_TEST_TAG) }
        app.settle()
    }

    /** Queues [tap] and steps single frames until Chats opens AI agents. The next frame composes that page. */
    private fun openVisitByFrames(
        state: WhiteNoiseAppState,
        tap: AgentPromptAction,
    ) {
        val setup = state.firstRunChats
        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread { setup.queue(WelcomeAction.ConnectAgent.name, prompt = tap) }
        var frames = 0
        while (setup.pendingAction != null && frames++ < MAX_FRAMES) composeRule.mainClock.advanceTimeByFrame()
        assertNull("Chats must have opened AI agents", setup.pendingAction)
    }

    /** Opens a chat over the visit the way a tapped notification does, then lets time run again. */
    private fun replaceWithChat(holder: MainShellStateHolder) {
        val navigator = holder.sectionState.navigator
        assertEquals(ShellRoute.Settings(SettingsDetail.AiAgents), navigator.stack.last())
        val account = ConversationTimelineTestIds.ACCOUNT_REF
        val group = conversationTimelineTestGroup()
        val chat =
            ShellRoute.Conversation(
                account,
                group.groupIdHex,
                ConversationOpenContext(pinnedAccountRef = account),
                ChatListItem(group, null, null, 2, null),
            )
        composeRule.runOnUiThread { navigator.dispatch(ShellNavEvent.CommitNotificationRoute(chat)) }
        composeRule.mainClock.autoAdvance = true
        app.settle()
    }

    /** Turns the phone from upright to upside down and holds it there. */
    private fun flip(
        sensors: SensorManager,
        gravity: Sensor,
    ) {
        val poses = List(8) { 20f } + List(12) { 20f + 160f * (it + 1) / 12 } + List(10) { 180f }
        poses.forEachIndexed { step, pitch ->
            val radians = Math.toRadians(pitch.toDouble())
            val values = floatArrayOf(0f, (9.81 * cos(radians)).toFloat(), (9.81 * sin(radians)).toFloat())
            val timestamp = (1_000L + step * 40L) * 1_000_000L
            val event =
                SensorEventBuilder
                    .newBuilder()
                    .setSensor(gravity)
                    .setValues(values)
                    .setTimestamp(timestamp)
            composeRule.runOnIdle { shadowOf(sensors).sendSensorEventToListeners(event.build()) }
        }
    }

    /** An app whose account was just created by first start. */
    private fun createdAccount() =
        ReturnFixture().also { fixture ->
            val setup = fixture.appState.firstRunChats
            runBlocking { setup.recordCreated(ConversationTimelineTestIds.ACCOUNT_REF, "Cedar Wren") }
        }

    /** Mounts the app as setup leaves it after [tap] and waits for Chats to open AI agents, its key still unknown. */
    private fun firstVisit(
        tap: AgentPromptAction,
        exercise: (WhiteNoiseAppState, MainShellStateHolder) -> Unit,
    ) {
        val fixture = createdAccount()
        fixture.appState.firstRunChats.queue(WelcomeAction.ConnectAgent.name, prompt = tap)
        app.withMountedApp(fixture) { _, holder ->
            app.awaitCondition { app.shown(COPY_TAG) }
            app.settle()
            composeRule.onNodeWithTag(COPY_TAG).assertIsNotEnabled()
            shadowOf(context).clearNextStartedActivities()
            exercise(fixture.appState, holder)
        }
    }

    /** Publishes the created account's key the way a finished native lookup does. */
    private fun resolveKey(state: WhiteNoiseAppState) {
        composeRule.runOnIdle {
            state.profiles.publishNpubPresentation(ConversationTimelineTestIds.ACCOUNT_ID, NPUB)
        }
        app.settle()
    }

    /** Opens AI agents from Settings, as a later visit does. */
    private fun reopen(holder: MainShellStateHolder) {
        composeRule.runOnIdle { holder.restoreSection(MainSection.Settings, SettingsDetail.AiAgents) }
        app.awaitCondition { app.shown(COPY_TAG) }
        app.settle()
    }

    /** The copied text, or null while the clipboard is empty. */
    private fun copied(): String? {
        val clip = clipboard.primaryClip ?: return null
        return if (clip.itemCount > 0) clip.getItemAt(0).coerceToText(context).toString() else null
    }

    private companion object {
        const val COPY_TAG = "ai_agents.copy_setup_prompt"
        const val MAX_FRAMES = 60
        const val SHARE_ID = "incoming-share"
        val NPUB = "npub1" + "a".repeat(58)
    }
}
