package dev.ipf.whitenoise.android.widget

import android.Manifest
import android.app.Activity
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.BadParcelableException
import android.os.Bundle
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Locale

/** Verifies inbound-intent guarding, FLAG_SECURE, and overlay hiding on ConversationWidgetConfigureActivity. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConversationWidgetConfigureActivityTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun grantOverlayPermission() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
    }

    /** A malformed intent whose extras throw on read finishes cleanly with RESULT_CANCELED and FLAG_SECURE set. */
    @Test
    fun malformedInboundIntentFinishesSafelyWithSecureFlags() {
        val badIntent =
            object : Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE) {
                override fun getExtras(): Bundle = throw BadParcelableException(UNREADABLE_EXTRA_ERROR)
            }
        val controller = Robolectric.buildActivity(ConversationWidgetConfigureActivity::class.java, badIntent).create()
        val activity = controller.get()

        assertTrue(activity.isFinishing)
        assertEquals(Activity.RESULT_CANCELED, shadowOf(activity).resultCode)
        assertTrue((activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0)
        assertTrue(activity.window.hasHideOverlayWindowsFlag())
    }

    /** A valid widget configuration launch stays active with FLAG_SECURE and overlay hiding enabled. */
    @Test
    fun validWidgetLaunchStaysOpenWithSecureAndOverlayHardening() {
        val manager = AppWidgetManager.getInstance(context)
        val provider = ComponentName(context, ConversationWidgetProvider::class.java)
        val info = AppWidgetProviderInfo().apply { this.provider = provider }
        shadowOf(manager).addInstalledProvider(info)
        val widgetId = 42
        shadowOf(manager).addBoundWidget(widgetId, info)

        val launch =
            Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
        val controller = Robolectric.buildActivity(ConversationWidgetConfigureActivity::class.java, launch).create()
        val activity = controller.get()

        assertFalse(activity.isFinishing)
        assertTrue((activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0)
        assertTrue(activity.window.hasHideOverlayWindowsFlag())
    }

    /** All-accounts widget rows display sanitized profile titles and never leak raw account labels (#5136). */
    @Test
    fun allAccountsWidgetRowHidesRawAccountLabelAndSanitizesProfileTitle() {
        val cases =
            listOf(
                "Alice\u202E" to "Alice: Team",
                null to "${context.getString(R.string.profile)}: Team",
                "npub1leakedaccountidentifier" to "${context.getString(R.string.profile)}: Team",
                "NPUB1LEAKEDACCOUNTIDENTIFIER" to "${context.getString(R.string.profile)}: Team",
                "\u202ENpub1MixedCaseIdentifier" to "${context.getString(R.string.profile)}: Team",
                "a".repeat(64) to "${context.getString(R.string.profile)}: Team",
                "A".repeat(64) to "${context.getString(R.string.profile)}: Team",
            )
        cases.forEach { (displayTitle, expected) ->
            val titleText = allAccountsRowTitle(displayTitle)
            assertEquals(expected, titleText)
            assertFalse(RAW_LABEL in titleText)
            assertFalse("npub1" in titleText.lowercase(Locale.ROOT))
            assertFalse('\u202E' in titleText)
        }
        assertEquals("Profile 1", widgetProfileTitle("NPUB1LEAKEDACCOUNTIDENTIFIER", "Profile", 0))
        assertEquals("Profile 2", widgetProfileTitle("\u202ENPUB1LEAKED", "Profile", 1))
        assertEquals("Alice", widgetProfileTitle("Alice\u202E", "Profile", 0))
    }

    /** French separates the account from the chat with a no-break space before the colon. */
    @Test
    @Config(qualifiers = "fr")
    fun allAccountsWidgetRowSpacesTheColonTheFrenchWay() {
        assertEquals("Alice\u00A0: Team", allAccountsRowTitle("Alice"))
    }

    /** Chinese separates the account from the chat with a full-width colon and no space. */
    @Test
    @Config(qualifiers = "zh")
    fun allAccountsWidgetRowUsesTheChineseFullWidthColon() {
        assertEquals("Alice：Team", allAccountsRowTitle("Alice"))
    }

    /** The title an all-accounts widget shows for the chat "Team" of an account whose profile reads [displayTitle]. */
    private fun allAccountsRowTitle(displayTitle: String?): String {
        val choice = ConversationWidgetChoice(account = RAW_LABEL, unreadOnly = false, allAccounts = true)
        val row =
            ConversationWidgetRow(
                account = RAW_LABEL,
                group = "11".repeat(32),
                title = "Team",
                unread = false,
                accountDisplayTitle = displayTitle,
            )
        val root = conversationWidgetViews(context, 7, listOf(row), choice).apply(context, FrameLayout(context))
        return root.findViewById<TextView>(R.id.widget_row_title).text.toString()
    }

    /** True when the window hides non-system overlays, read through the platform's private layout flags. */
    private fun Window.hasHideOverlayWindowsFlag(): Boolean {
        val lpClass = WindowManager.LayoutParams::class.java
        val privateFlags = lpClass.getField("privateFlags").getInt(attributes)
        val flag = lpClass.getField("SYSTEM_FLAG_HIDE_NON_SYSTEM_OVERLAY_WINDOWS").getInt(null)
        return (privateFlags and flag) != 0
    }

    private companion object {
        const val UNREADABLE_EXTRA_ERROR = "ClassNotFoundException when unmarshalling"
        const val RAW_LABEL = "internal-account-secret-ref"
    }
}
