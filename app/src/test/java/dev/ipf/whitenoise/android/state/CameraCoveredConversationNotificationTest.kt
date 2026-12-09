package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import dev.ipf.whitenoise.android.AppForegroundActivities
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Covers notification delivery across the conversation camera handoff. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CameraCoveredConversationNotificationTest {
    /** An incoming message posts while the camera covers the chat and stays quiet after returning. */
    @Test
    fun cameraCoveredChatPostsNotificationWhileAppStaysForeground() =
        runBlocking {
            val context: Application = RuntimeEnvironment.getApplication()
            shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val manager = context.getSystemService(NotificationManager::class.java)
            val fixture = NotificationBootstrapTestFixture(context = context, emitStartupNotification = false)
            val state = fixture.appState
            val main = Activity()
            val camera = Activity()
            val tracker =
                AppForegroundActivities(
                    tracks = { it === main || it === camera },
                    hostsConversation = { it === main },
                    onConversationHostChanged = state::setConversationHostVisible,
                    onChanged = { _, foreground ->
                        state.setAppInForeground(foreground, dismissRetainedVisibleConversation = false)
                    },
                )
            val incoming = fixture.update
            val key = LocalNotificationFormatter.conversationDismissalKey(incoming.accountRef, incoming.groupIdHex)
            manager.cancelAll()
            try {
                fixture.bootstrap()
                tracker.onActivityPostStarted(main)
                state.setActiveConversationFromUi(incoming.accountRef, incoming.groupIdHex, dismissOpened = false)

                tracker.onActivityPostStarted(camera)
                tracker.onActivityPostStopped(main)
                assertTrue(state.appInForeground)
                assertFalse(state.isConversationReadVisible(incoming.accountRef, incoming.groupIdHex))
                fixture.runWithMainLooperPumping { state.processNotificationUpdateForTest(incoming) }
                assertTrue(
                    "The camera-covered chat should notify",
                    manager.activeNotifications.any { it.tag == key.tag },
                )

                tracker.onActivityPostStarted(main)
                tracker.onActivityPostStopped(camera)
                assertTrue(state.isConversationReadVisible(incoming.accountRef, incoming.groupIdHex))
                manager.cancelAll()
                val next = incoming.copy(notificationKey = "message:camera-return", messageIdHex = "camera-return")
                fixture.runWithMainLooperPumping { state.processNotificationUpdateForTest(next) }
                assertFalse("The visible chat should stay quiet", manager.activeNotifications.any { it.tag == key.tag })
            } finally {
                fixture.close()
                manager.cancelAll()
            }
        }
}
