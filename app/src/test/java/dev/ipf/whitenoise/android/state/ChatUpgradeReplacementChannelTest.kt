package dev.ipf.whitenoise.android.state

import android.app.NotificationChannel
import android.app.NotificationManager
import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import dev.ipf.whitenoise.android.notifications.ConversationNotificationChannels
import dev.ipf.whitenoise.android.notifications.ConversationNotificationRoutingPreferences
import dev.ipf.whitenoise.android.notifications.ConversationNotificationScope
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.NotificationChannels
import dev.ipf.whitenoise.android.notifications.OverridableConversationNotificationCategory
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A confirmed replacement cannot route around a platform block while its delivery preferences are moving. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatUpgradeReplacementChannelTest {
    private val context = RuntimeEnvironment.getApplication()
    private val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
    private val update = bootstrapNotificationUpdate(groupIdHex = "bb22")
    private val previous = "aa11"
    private val shortcut = checkNotNull(conversationShortcutId(update.accountRef, update.groupIdHex))
    private val parent = ConversationNotificationChannels.primaryMessageParent(isDm = false).id
    private val chosen = ConversationVibrationPattern.LONG

    /** The selected predecessor pattern has no copy yet and the new chat already has notifications disabled. */
    @Test
    fun missingSelectedChildHonorsTheBlockedReplacement() =
        withConfirmedRoute { app ->
            app.conversationVibrationPreferences.setPattern(update.accountRef, previous, chosen)
            seed(parent, NotificationManager.IMPORTANCE_NONE)
            val delivery = resolve(app)
            assertTrue(delivery.blocked)
            assertNull(delivery.channelId)
            assertNull(manager.getNotificationChannel(channelId(parent, chosen)))
        }

    /** The explicitly selected child wins over a block on a different vibration pattern. */
    @Test
    fun existingSelectionWinsOverAnUnselectedDefault() =
        withConfirmedRoute { app ->
            app.conversationVibrationPreferences.setPattern(update.accountRef, update.groupIdHex, chosen)
            seed(parent, NotificationManager.IMPORTANCE_NONE)
            seed(parent, NotificationManager.IMPORTANCE_DEFAULT, chosen)
            val delivery = resolve(app)
            assertFalse(delivery.blocked)
            assertEquals(channelId(parent, chosen), delivery.channelId)
        }

    /** Choosing shared mentions leaves a disabled, unused mention child out of the decision. */
    @Test
    fun explicitSharedScopeDoesNotConsultTheOldCustomChild() =
        withConfirmedRoute { app ->
            val routing = ConversationNotificationRoutingPreferences(context)
            val category = OverridableConversationNotificationCategory.MENTIONS
            assertTrue(routing.set(shortcut, category, ConversationNotificationScope.USE_GLOBAL_DEFAULT))
            seed(NotificationChannelSpec.MENTIONS.id, NotificationManager.IMPORTANCE_NONE)
            val delivery = resolve(app, mention = true)
            assertFalse(delivery.blocked)
            assertNull(delivery.channelId)
        }

    /** Resolve the same Android fallback used by the quiet card while the confirmed transfer waits. */
    private suspend fun resolve(
        app: WhiteNoiseAppState,
        mention: Boolean = false,
    ) = checkNotNull(
        app.readUpgradeFallbackDelivery(
            update.copy(isMention = mention),
            NotificationUpgradePredecessors(setOf(previous)),
            agentFailure = false,
        ),
    )

    /** Install category parents and use the real per-chat settings stores. */
    private fun withConfirmedRoute(check: suspend (WhiteNoiseAppState) -> Unit) =
        runBlocking {
            installLocalStoreTestKeys()
            NotificationChannels.ensureChannels(context)
            NotificationBootstrapTestFixture(context = context, emitStartupNotification = false).use { fixture ->
                check(fixture.appState)
            }
        }

    /** Register one existing Android child without running the transfer that would create other children. */
    private fun seed(
        category: String,
        importance: Int,
        pattern: ConversationVibrationPattern = ConversationVibrationPattern.SYSTEM_DEFAULT,
    ) {
        val channel = NotificationChannel(channelId(category, pattern), "Replacement", importance)
        channel.setConversationId(category, shortcut)
        manager.createNotificationChannel(channel)
    }

    /** Uses the production id for each chat, parent and vibration pattern. */
    private fun channelId(
        category: String,
        pattern: ConversationVibrationPattern,
    ) = ConversationNotificationChannels.conversationChannelId(category, shortcut, pattern)
}
