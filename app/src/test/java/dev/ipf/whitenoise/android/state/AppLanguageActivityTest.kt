package dev.ipf.whitenoise.android.state

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.core.os.LocaleListCompat
import androidx.test.core.app.ActivityScenario
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTestApplication
import dev.ipf.whitenoise.android.ui.conversation.media.ConversationCameraActivity
import dev.ipf.whitenoise.android.widget.ConversationWidgetConfigureActivity
import dev.ipf.whitenoise.android.widget.ConversationWidgetProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

private const val WIDGET_ID = 42

/** Screens outside the main window use the language chosen in the app on Android 11 and 12 too. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 32], qualifiers = "en-rUS", application = MediaDecodeTestApplication::class)
class AppLanguageActivityTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()

    /** The chosen language is process state, so each test puts the device's language back. */
    @After
    fun followTheDeviceLanguageAgain() {
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
    }

    /** The camera and the widget setup each read their text in the app's language. */
    @Test
    fun everyScreenOutsideTheMainWindowUsesTheAppLanguage() {
        applyApplicationLanguageTag("de")

        listOf(
            ConversationCameraActivity::class.java,
            ConversationWidgetConfigureActivity::class.java,
        ).forEach { type ->
            val activity: ComponentActivity = Robolectric.buildActivity(type).get()
            assertEquals(type.simpleName, "Unterhaltungs-Widget", activity.getString(R.string.widget_title))
        }
    }

    /** The composed screen shows that text, not only the activity's own resources. */
    @Test
    fun widgetSetupIsShownInTheAppLanguage() {
        applyApplicationLanguageTag("de")

        ActivityScenario.launch<ConversationWidgetConfigureActivity>(widgetSetup()).use {
            composeRule.onNodeWithText("Unterhaltungs-Widget").assertExists()
        }
    }

    /** Without a choice in the app these screens keep the device's language. */
    @Test
    fun widgetSetupKeepsTheDeviceLanguageWithoutAChoice() {
        ActivityScenario.launch<ConversationWidgetConfigureActivity>(widgetSetup()).use {
            composeRule.onNodeWithText("Conversations widget").assertExists()
        }
    }

    /** A new activity outside AppCompat would show the device's language below Android 13. */
    @Test
    fun onlyActivitiesWithoutTextAreOutsideTheAppLanguage() {
        val declaration = Regex("""class\s+(\w+)[^{]*:\s*ComponentActivity\(\)""")
        val outside =
            appMainKotlinFiles().flatMap { file ->
                declaration.findAll(file.readText()).map { it.groupValues[1] }
            }

        assertEquals(
            "An activity with text extends AppLanguageActivity",
            setOf("AmberSignerRelayActivity", "AppLanguageActivity", "ConversationWidgetTapActivity"),
            outside.toSet(),
        )
    }

    /** A valid configuration launch for a widget this app owns. */
    private fun widgetSetup(): Intent {
        val provider = ComponentName(app, ConversationWidgetProvider::class.java)
        val info = AppWidgetProviderInfo().apply { this.provider = provider }
        shadowOf(AppWidgetManager.getInstance(app)).apply {
            addInstalledProvider(info)
            addBoundWidget(WIDGET_ID, info)
        }
        return Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE)
            .setClass(app, ConversationWidgetConfigureActivity::class.java)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, WIDGET_ID)
    }
}
