package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import dev.ipf.whitenoise.android.ui.conversation.ConversationNotificationReadThroughEffect
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationEntryUnreadSnapshot
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationNotificationReadThroughEffectTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun readThroughWaitsForEachMountedEntryToCaptureItsUnreadProjection() {
        val entryRequest = mutableIntStateOf(1)
        val projectedUnreadId = mutableStateOf<String?>(null)
        val cursor = "notification-message"
        val forwarded = mutableListOf<String>()

        composeRule.setContent {
            val entry = entryRequest.intValue
            val unreadId = projectedUnreadId.value
            val snapshot =
                rememberConversationEntryUnreadSnapshot(
                    controllerIdentity = entry,
                    projectionUnread = if (unreadId == null) 0 else 1,
                    projectionFirstUnreadMessageId = unreadId,
                    projectionAvailable = unreadId != null,
                    timeline = emptyList(),
                    readAnchorMessageId = null,
                )
            ConversationNotificationReadThroughEffect(entry, cursor, snapshot.projectionCaptured) {
                forwarded.add(it)
            }
        }
        composeRule.runOnIdle { assertEquals(emptyList<String>(), forwarded) }

        composeRule.runOnIdle { projectedUnreadId.value = "first-unread" }
        composeRule.runOnIdle { assertEquals(listOf(cursor), forwarded) }

        composeRule.runOnIdle { projectedUnreadId.value = null }
        composeRule.runOnIdle { assertEquals(listOf(cursor), forwarded) }

        composeRule.runOnIdle { entryRequest.intValue++ }
        composeRule.runOnIdle { assertEquals(listOf(cursor), forwarded) }

        composeRule.runOnIdle { projectedUnreadId.value = "next-unread" }
        composeRule.runOnIdle { assertEquals(listOf(cursor, cursor), forwarded) }
    }
}
