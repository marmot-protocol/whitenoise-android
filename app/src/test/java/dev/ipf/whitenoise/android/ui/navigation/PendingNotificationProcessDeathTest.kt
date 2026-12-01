package dev.ipf.whitenoise.android.ui.navigation

import android.app.Notification
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.notifications.NotificationInboundState
import dev.ipf.whitenoise.android.notifications.NotificationNavigation
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.NotificationTargetKind
import dev.ipf.whitenoise.android.notifications.applyBoundToIntent
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi", application = ContractShellTestApplication::class)
class PendingNotificationProcessDeathTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private val application: WhiteNoiseApplication = ApplicationProvider.getApplicationContext()
    private val taskLaunch = Intent(application, MainActivity::class.java)
    private val activities = mutableListOf<ActivityController<MainActivity>>()
    private val destination =
        NotificationTarget(
            ConversationTimelineTestIds.ACCOUNT_REF,
            ConversationTimelineTestIds.GROUP_ID,
            messageIdHex = null,
            kind = NotificationTargetKind.MESSAGE,
        )

    /** Restores a tap delivered to a running Activity once, without saving its unfinished reply. */
    @Test
    fun pendingWarmTapOpensItsChatOnceAfterProcessDeathWithoutReplyText() {
        val fixture = ReturnFixture()
        val bootstrap = CompletableDeferred<Unit>()
        val app = fixture.appState
        setPhase(app, AppPhase.Bootstrapping)
        runBlocking { app.accountSession.bootstrapAttempts.currentOrStart { bootstrap } }
        ContractShellTestApplication.fixtureAppState = app
        try {
            withGlobalSnapshotApply {
                try {
                    exerciseTapWaitingForStartup(app)
                } finally {
                    activities
                        .filterNot { it.get().isDestroyed }
                        .forEach { it.pause().stop().destroy() }
                }
            }
        } finally {
            bootstrap.complete(Unit)
            application.mainShellProcessState.release()
            ContractShellTestApplication.fixtureAppState = null
        }
    }

    /** Delivers the tap through onNewIntent and returns only the original launch intent on recreation. */
    private fun exerciseTapWaitingForStartup(app: WhiteNoiseAppState) {
        val activity = Robolectric.buildActivity(MainActivity::class.java, Intent(taskLaunch)).setup()
        activities += activity
        activity.newIntent(boundTapWithDraft())
        assertEquals("the live tap carries the reply", REPLY_TEXT, inbound(activity).target?.replyDraft?.text)
        val process = application.mainShellProcessState
        assertNull("the tap has not opened the conversation yet", process.selectedChat.value)

        val firstRestore = restoreAfterProcessDeath(activity)
        assertEquals("the pending tap must survive without reply text", destination, inbound(firstRestore).target)
        val restored = restoreAfterProcessDeath(firstRestore)
        assertEquals("a second restore still owes the pending tap", destination, inbound(restored).target)
        composeRule.runOnIdle { setPhase(app, AppPhase.Ready) }
        awaitCondition { process.selectedChat.value?.id == destination.groupIdHex && inbound(restored).target == null }

        val again = restoreAfterProcessDeath(restored)
        awaitCondition {
            composeRule.onAllNodesWithTag("chat.row.${destination.groupIdHex}").fetchSemanticsNodes().isNotEmpty()
        }
        assertNull("a handled tap must not be restored", inbound(again).target)
        assertNull("process death after handling must not reopen the notification's chat", process.selectedChat.value)
    }

    /** Saves the actual Activity state, drops retained owners and recreates from a parcel and the original intent. */
    private fun restoreAfterProcessDeath(activity: ActivityController<MainActivity>): ActivityController<MainActivity> {
        val saved = Bundle()
        activity.pause().stop()
        activity.saveInstanceState(saved)
        activity.destroy()
        application.mainShellProcessState.release()
        val restored =
            Parcel.obtain().run {
                try {
                    writeBundle(saved)
                    val bytes = marshall()
                    assertFalse("no saved reply", bytes.toString(Charsets.UTF_16LE).contains(REPLY_TEXT))
                    assertFalse("saved state must exclude the reply", bytes.decodeToString().contains(REPLY_TEXT))
                    setDataPosition(0)
                    requireNotNull(readBundle(MainActivity::class.java.classLoader))
                } finally {
                    recycle()
                }
            }
        return Robolectric.buildActivity(MainActivity::class.java, Intent(taskLaunch)).setup(restored).also {
            activities += it
        }
    }

    /** Uses the production card signature so MainActivity accepts the SystemUI reply draft. */
    private fun boundTapWithDraft(): Intent =
        Intent(application, MainActivity::class.java).also { tap ->
            val tokens = NotificationTapTokens.create(application)
            val key = "pending-warm-notification"
            val signature = checkNotNull(tokens.signatureFor(key, destination))
            NotificationNavigation.applyBoundToIntent(tap, destination, key, signature)
            tap.putExtra(Notification.EXTRA_REMOTE_INPUT_DRAFT, REPLY_TEXT)
        }

    /** Reads the same Activity-owned ViewModel that supplies the shell's pending target. */
    private fun inbound(activity: ActivityController<MainActivity>): NotificationInboundState =
        ViewModelProvider(activity.get())[NotificationInboundState::class.java]

    /** Changes the fixture's startup phase without bootstrapping a native runtime. */
    private fun setPhase(
        app: WhiteNoiseAppState,
        phase: AppPhase,
    ) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setPhase", AppPhase::class.java)
            .apply { isAccessible = true }
            .invoke(app, phase)
    }

    /** Lets the production shell settle asynchronous navigation. */
    private fun awaitCondition(condition: () -> Boolean) {
        composeRule.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
        composeRule.waitForIdle()
    }

    private companion object {
        const val REPLY_TEXT = "private unfinished notification reply #4537"
    }
}
