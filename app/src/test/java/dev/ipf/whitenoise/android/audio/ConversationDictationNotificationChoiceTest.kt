package dev.ipf.whitenoise.android.audio

import android.app.Notification
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.NotificationStreamForegroundService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Notification affordances share the controller's explicit choice and dispatch ownership. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
internal class ConversationDictationNotificationChoiceTest : ConversationDictationForegroundTestCase() {
    /** The last Paste or Send tap before delivery decides the outcome, whichever silence choice is stored. */
    @Test
    fun latestNotificationChoiceWinsBeforeDeliveryForEitherStoredPreference() =
        runTest {
            ConversationDictationDeliveryMode.entries.forEach { preference ->
                ConversationDictationDeliveryMode.entries.forEach { finalChoice ->
                    val harness = DictationForegroundTestHost(this, preference)
                    ConversationDictationForegroundService.hostResolver = { harness }
                    val lifecycle = Robolectric.buildService(NotificationStreamForegroundService::class.java).create()
                    try {
                        val service = lifecycle.get()
                        service.onStartCommand(startIntent(service, harness), 0, 1)
                        val first = if (finalChoice == ConversationDictationDeliveryMode.SendOnFinish) 1 else 2
                        service.onStartCommand(actionCommand(service, harness, notificationActions[first]), 0, 2)
                        assertNativeNotificationActions(service, harness, service.foreground.foregroundNotification())
                        val last = if (finalChoice == ConversationDictationDeliveryMode.SendOnFinish) 2 else 1
                        val lastIntent = actionCommand(service, harness, notificationActions[last])
                        service.onStartCommand(lastIntent, 0, 3)
                        service.onStartCommand(lastIntent, 0, 4)
                        assertEquals(finalChoice, harness.conversationDictation.processingDeliveryMode)
                        assertNativeNotificationActions(service, harness, service.foreground.foregroundNotification())
                        val listener = harness.platform.listener
                        listener.onResult("latest notification choice")
                        runCurrent()
                        listener.onResult("stale duplicate")
                        val send = finalChoice == ConversationDictationDeliveryMode.SendOnFinish
                        assertEquals(
                            if (send) listOf("latest notification choice") else emptyList<String>(),
                            harness.sent,
                        )
                        assertEquals(if (send) "" else "latest notification choice", harness.draft.text)
                        assertTrue(harness.conversationDictation.state is ConversationDictationState.Idle)
                    } finally {
                        lifecycle.destroy()
                    }
                }
            }
        }

    /** An edit is saved, never sent, so its card offers Cancel and Paste and does not mention sending. */
    @Test
    fun editTargetOffersCancelAndPasteOnly() {
        val harness = DictationForegroundTestHost(editedMessage = "message")
        ConversationDictationForegroundService.hostResolver = { harness }
        val lifecycle = Robolectric.buildService(NotificationStreamForegroundService::class.java).create()
        try {
            val service = lifecycle.get()
            service.onStartCommand(startIntent(service, harness), 0, 1)
            harness.platform.listener.onReady()
            val card = service.foreground.foregroundNotification()
            assertNativeNotificationActions(service, harness, card, expectedCount = 2)
            assertEquals(
                service.getString(R.string.dictation_listening),
                card.extras.getCharSequence(Notification.EXTRA_TEXT),
            )
        } finally {
            lifecycle.destroy()
        }
    }

    /** Until the message is handed over the card still offers a way out, and a tap on it sends nothing (#5926). */
    @Test
    fun aPreparedSendCanBePastedOrCancelledFromTheNotification() =
        runTest {
            for ((index, draft) in listOf(0 to "", 1 to "prepared text")) {
                val preparation = CompletableDeferred<Unit>()
                val harness = DictationForegroundTestHost(scope = this, onSendPrepared = { preparation.await() })
                ConversationDictationForegroundService.hostResolver = { harness }
                val lifecycle = Robolectric.buildService(NotificationStreamForegroundService::class.java).create()
                try {
                    val service = lifecycle.get()
                    service.onStartCommand(startIntent(service, harness), 0, 1)
                    service.onStartCommand(actionCommand(service, harness, notificationActions.last()), 0, 2)
                    harness.platform.listener.onResult("prepared text")
                    runCurrent()

                    assertFalse(harness.conversationDictation.deliveryInProgress)
                    assertNativeNotificationActions(service, harness, service.foreground.foregroundNotification())
                    service.onStartCommand(actionCommand(service, harness, notificationActions[index]), 0, 3)
                    preparation.complete(Unit)
                    runCurrent()

                    assertEquals(emptyList<String>(), harness.sent)
                    assertEquals(draft, harness.draft.text)
                    assertTrue(harness.conversationDictation.state is ConversationDictationState.Idle)
                } finally {
                    preparation.complete(Unit)
                    lifecycle.destroy()
                }
            }
        }

    /** Once delivery is claimed the card drops every action, and replayed taps change nothing until it finishes. */
    @Test
    fun dispatchClaimOmitsAllNotificationActionsUntilDeliveryCompletes() =
        runTest {
            val delivery = CompletableDeferred<Unit>()
            val harness = DictationForegroundTestHost(scope = this, onDispatchClaimed = { delivery.await() })
            ConversationDictationForegroundService.hostResolver = { harness }
            val lifecycle = Robolectric.buildService(NotificationStreamForegroundService::class.java).create()
            try {
                val service = lifecycle.get()
                service.onStartCommand(startIntent(service, harness), 0, 1)
                val active = service.foreground.foregroundNotification()
                assertTrue(active.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING))
                assertTrue(active.flags and Notification.FLAG_ONGOING_EVENT != 0)
                assertEquals(
                    service.getString(R.string.dictation_notification_title),
                    active.extras.getCharSequence(Notification.EXTRA_TITLE),
                )
                assertNull(active.contentView)
                assertFalse(active.extras.getBoolean(Notification.EXTRA_COLORIZED))
                val commands = notificationActions.map { actionCommand(service, harness, it) }
                service.onStartCommand(commands.last(), 0, 2)
                harness.platform.listener.onResult("claimed dispatch")
                runCurrent()
                assertTrue(harness.conversationDictation.deliveryInProgress)
                assertFalse(harness.conversationDictation.completionActionsEnabled)
                assertNativeNotificationActions(
                    service,
                    harness,
                    service.foreground.foregroundNotification(),
                    expectedCount = 0,
                )
                commands.forEachIndexed { index, command -> service.onStartCommand(command, 0, index + 3) }
                runCurrent()
                assertTrue(harness.conversationDictation.deliveryInProgress)
                assertEquals(listOf("claimed dispatch"), harness.sent)
                assertEquals(TextFieldValue(""), harness.draft)
                delivery.complete(Unit)
                runCurrent()
                assertTrue(harness.conversationDictation.state is ConversationDictationState.Idle)
                assertEquals(listOf("claimed dispatch"), harness.sent)
            } finally {
                delivery.complete(Unit)
                runCurrent()
                lifecycle.destroy()
            }
        }
}
