package dev.ipf.whitenoise.android.notifications

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.QUICK_REACTION_SETTING
import dev.ipf.whitenoise.android.state.SettingOwner
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A cold notification action uses its card's account and chat even before the app loads accounts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ScopedNotificationQuickReactionsTest {
    @Test
    fun coldReactionUsesOwnCardAndChat() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Application>()
            val appState =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                    accountIdHexResolver = { null },
                    accounts = emptyList(),
                    activeAccountRef = null,
                )
            val application = NotificationWorkerTestApplication(context, appState)
            val action = testNotificationAction(NotificationActionKind.REACT)
            val owner = SettingOwner(action.target.accountRef, "a1".repeat(32))
            val chat = SettingScope.Chat(owner, action.target.groupIdHex)
            val device = listOf("🔥", "👍", "❤️", "😂", "😮", "😢")
            val local = listOf("👀", "👍", "❤️", "😂", "😮", "😢", "🚀", "✅")
            appState.scopedSettings.set(QUICK_REACTION_SETTING, SettingScope.Device, device).getOrThrow()
            appState.scopedSettings.set(QUICK_REACTION_SETTING, chat, local).getOrThrow()
            assertNull(appState.settingOwner(action.target.accountRef))

            val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
            val channel = "quick-reactions"
            val notificationChannel = NotificationChannel(channel, channel, NotificationManager.IMPORTANCE_DEFAULT)
            manager.createNotificationChannel(notificationChannel)
            val receiver =
                Person
                    .Builder()
                    .setName("Account A")
                    .setKey(owner.accountIdHex)
                    .build()
            val card =
                NotificationCompat
                    .Builder(context, channel)
                    .setSmallIcon(R.drawable.ic_mood)
                    .setStyle(NotificationCompat.MessagingStyle(receiver).addMessage("Message", 1L, receiver))
                    .build()
            manager.notify(action.notificationTag, action.notificationId, card)

            assertEquals(local.take(6), notificationActionQuickReactions(application, action))
            val missingCard = action.copy(notificationId = action.notificationId + 1)
            assertEquals(device, notificationActionQuickReactions(application, missingCard))
        }
}
