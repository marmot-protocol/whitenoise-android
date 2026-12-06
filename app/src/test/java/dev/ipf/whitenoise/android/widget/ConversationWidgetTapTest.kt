package dev.ipf.whitenoise.android.widget

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.notifications.NotificationNavigation
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.NotificationTargetKind
import dev.ipf.whitenoise.android.parseNotificationTarget
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.navigation.NotificationRouteHarness
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A widget row tapped before the app is running waits for it to start, then checks the account, the chat and the
 * widget's saved choice as they stand once it has started.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationWidgetTapTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val store get() = ConversationWidgetConfiguration(context)

    /** Saves widget [WIDGET]'s choice for [ACCOUNT] under an in-memory key, with the device unlocked. */
    @Before fun configureWidget() {
        context.installWidgetTestKey()
        runBlocking { assertTrue(store.save(WIDGET, ConversationWidgetChoice(ACCOUNT))) }
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(false)
    }

    /** Puts the production Keystore provider back for later tests. */
    @After fun restoreKeystore() {
        ConversationWidgetConfiguration.installKeyProvider(null)
    }

    /** A tap that waited for the app to start opens its chat, with a token the main screen accepts. */
    @Test fun aTapMadeBeforeTheAppRanOpensTheChatOnceItHasStarted() {
        val root = tapWhileTheAppStarts {}

        assertEquals(MainActivity::class.java.name, root.component?.className)
        assertEquals(NotificationTarget(ACCOUNT, GROUP, null, NotificationTargetKind.MESSAGE), handedOff(root))
    }

    /** The handed-off token is bound to its account, so the same intent naming another account opens nothing. */
    @Test fun theHandedOffTokenOpensOnlyItsOwnAccount() {
        val root = tapWhileTheAppStarts {}
        val target = checkNotNull(handedOff(root))

        NotificationNavigation.applyTargetExtras(root, target.copy(accountRef = "other-account"))

        assertNull(handedOff(root))
    }

    /** A widget set up for another account while the app starts opens the root, not the chat tapped before. */
    @Test fun aWidgetReconfiguredWhileTheAppStartsOpensTheRoot() {
        val root = tapWhileTheAppStarts { check(store.save(WIDGET, ConversationWidgetChoice("other-account"))) }

        assertNull(handedOff(root))
    }

    /** A widget removed while the app starts opens the root. */
    @Test fun aWidgetRemovedWhileTheAppStartsOpensTheRoot() {
        val root = tapWhileTheAppStarts { store.remove(WIDGET) }

        assertNull(handedOff(root))
    }

    /** An account the started app no longer lists opens the root. */
    @Test fun anAccountGoneOnceTheAppStartsOpensTheRoot() {
        val root = tapWhileTheAppStarts(listed = "other-account") {}

        assertNull(handedOff(root))
    }

    /**
     * Taps a row of widget [WIDGET] for [ACCOUNT]'s chat while the app is not running. [whileStarting] runs during
     * the wait for the app to start, which then lists only [listed].
     */
    private fun tapWhileTheAppStarts(
        listed: String = ACCOUNT,
        whileStarting: suspend () -> Unit,
    ): Intent {
        val row =
            Intent(context, ConversationWidgetTapActivity::class.java)
                .putExtra("account", ACCOUNT)
                .putExtra("group", GROUP)
                .putExtra("widget", WIDGET)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        return runBlocking {
            widgetTapIntent(context, row, keyguard) {
                whileStarting()
                startedState(listed)
            }
        }
    }

    /** A started app whose runtime lists [listed] and still holds the tapped chat. */
    private fun startedState(listed: String): WhiteNoiseAppState =
        context.widgetTestState(
            accounts = { listOf(testAccount(listed, "f".repeat(64))) },
            groupDetails = { _, _ -> NotificationRouteHarness.groupDetails() },
        )

    /** The chat target the main screen reads from [root], or null when it carries none it can trust. */
    private fun handedOff(root: Intent): NotificationTarget? {
        val tokens = NotificationTapTokens.create(context)
        return parseNotificationTarget(root, false, false, null, tokens)
    }

    private companion object {
        const val ACCOUNT = "account"
        const val WIDGET = 7
        val GROUP = NotificationRouteHarness.SHARED_GROUP
    }
}
