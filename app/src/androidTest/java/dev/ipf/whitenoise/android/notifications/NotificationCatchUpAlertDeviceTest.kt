package dev.ipf.whitenoise.android.notifications

import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.NotificationTrafficClassFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device evidence for #1579: as seen by a NotificationListenerService, a catch-up cohort gets one
 * sound and vibration opportunity, later cards of the cohort arrive with the alert-once flag, and a
 * live message right after catch-up settles alerts normally again, well inside the live-burst window.
 */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class NotificationCatchUpAlertDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val listenerProvisioner = NotificationTimingListenerProvisioner(instrumentation)
    private val catchUpWindow = NotificationCatchUpWindow(tailMs = CATCH_UP_TAIL_MS)
    private val target = LocalNotificationFormatter.conversationDismissalKey(ACCOUNT_REF, GROUP_ID_HEX)

    /** Provisions emulator notification access while preserving permission state on physical devices. */
    @Before
    fun provisionNotificationAccess() {
        listenerProvisioner.provisionWithEmulatorPermission(LISTENER_CONNECT_TIMEOUT_MS)
    }

    /** Removes the fixture's card and only the listener grant this fixture added. */
    @After
    fun cleanUp() {
        NotificationManagerCompat.from(context).cancel(target.tag, target.id)
        listenerProvisioner.release()
    }

    /** Three backlog cards then one live card: the listener sees alert-once on exactly the cohort's followers. */
    @Test
    fun catchUpCohortAlertsOnceAndLiveMessageAlertsAgain() {
        val presenter =
            LocalNotificationPresenter(
                context = context,
                shortcutPublisher = { },
                alertBudget = NotificationAlertBudget(catchUpWindow),
            )
        presenter.ensureChannels()
        NotificationTimingDeviceEvents.arm(context.packageName, target.tag, target.id)

        catchUpWindow.open()
        val cohortFlags = (1..3).map { index -> postAndObserve(presenter, "backlog-$index") }
        catchUpWindow.close()
        SystemClock.sleep(CATCH_UP_TAIL_MS + TAIL_SETTLE_MS)
        val liveFlag = postAndObserve(presenter, "live")

        assertEquals(
            "one alert opportunity for the cohort, followers alert-once, then the live card alerts again",
            listOf(false, true, true, false),
            cohortFlags + liveFlag,
        )
    }

    /** Posts one card, returns its alert-once flag as the listener saw it, and drains any silent rewrite. */
    private fun postAndObserve(
        presenter: LocalNotificationPresenter,
        messageIdHex: String,
    ): Boolean {
        val posted = runBlocking { presenter.show(update = update(messageIdHex), shortNpub = { "npub1cohort" }) }
        assertTrue("the card for $messageIdHex must be written", posted)
        val first = NotificationTimingDeviceEvents.awaitPost(LISTENER_POST_TIMEOUT_MS)
        assertNotNull("listener did not report the card for $messageIdHex", first)
        // A later identity or avatar rewrite of the same card is always silent and is not the first post.
        var extra = NotificationTimingDeviceEvents.awaitPost(NO_ADDITIONAL_POST_WINDOW_MS)
        while (extra != null) {
            assertTrue("a rewrite must never ring again", extra.onlyAlertOnce)
            extra = NotificationTimingDeviceEvents.awaitPost(NO_ADDITIONAL_POST_WINDOW_MS)
        }
        assertNull(extra)
        assertFalse(first!!.key.isEmpty())
        return first.onlyAlertOnce
    }

    /** One synthetic group message for the fixture conversation, keyed by [messageIdHex]. */
    private fun update(messageIdHex: String): NotificationUpdateFfi =
        NotificationUpdateFfi(
            notificationKey = "catch-up-device-$messageIdHex",
            conversationKey = "catch-up-conversation",
            trigger = NotificationTriggerFfi.NEW_MESSAGE,
            trafficClass = NotificationTrafficClassFfi.STANDARD,
            accountRef = ACCOUNT_REF,
            accountIdHex = ACCOUNT_REF,
            groupIdHex = GROUP_ID_HEX,
            groupName = "Catch-up group",
            isDm = false,
            isMention = false,
            messageIdHex = messageIdHex,
            sender = NotificationUserFfi(accountIdHex = "catch-up-sender", displayName = "Sender", pictureUrl = null),
            receiver = NotificationUserFfi(accountIdHex = ACCOUNT_REF, displayName = "Receiver", pictureUrl = null),
            previewText = "Catch-up probe $messageIdHex",
            reactionEmoji = null,
            reactedToPreview = null,
            timestampMs = System.currentTimeMillis(),
            isFromSelf = false,
            sticker = null,
        )

    private companion object {
        const val ACCOUNT_REF = "catch-up-account"
        const val GROUP_ID_HEX = "catch-up-group"
        const val CATCH_UP_TAIL_MS = 300L
        const val TAIL_SETTLE_MS = 100L
        const val LISTENER_CONNECT_TIMEOUT_MS = 15_000L
        const val LISTENER_POST_TIMEOUT_MS = 5_000L
        const val NO_ADDITIONAL_POST_WINDOW_MS = 500L
    }
}
