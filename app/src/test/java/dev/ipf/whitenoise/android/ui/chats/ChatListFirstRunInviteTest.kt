package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.FileProviderStrategyCacheRule
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.FirstRunChats
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.topBarTestAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ChatListFirstRunInviteTest {
    @get:Rule val fileProviderCache = FileProviderStrategyCacheRule()

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun welcomeRunsAQueuedActionOnlyOnceTheCreatedAccountOpens() {
        val appState = topBarTestAppState(composeRule.activity.applicationContext, "first-run", "ab".repeat(32))
        val opened = mutableListOf<WelcomeAction>()
        // A row tapped on first launch before the account existed waits for the account setup created.
        appState.firstRunChats.queue(WelcomeAction.Learn.name)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                EmptyChats(appState = appState, onCreate = {}, onWelcome = { opened.add(it) })
            }
        }
        composeRule.runOnIdle {
            assertEquals(emptyList<WelcomeAction>(), opened)
            assertEquals(WelcomeAction.Learn.name, appState.firstRunChats.pendingAction)
        }

        runBlocking { appState.firstRunChats.recordCreated("first-run", "Apricot Heron") }
        composeRule.runOnIdle {
            assertEquals(listOf(WelcomeAction.Learn), opened)
            assertNull(appState.firstRunChats.pendingAction)
        }
        composeRule.onNodeWithText("Your account is ready").assertExists()
        composeRule.onNodeWithText("Apricot Heron", substring = true).assertExists()
    }

    @Test
    fun coldStartOpensTheSavedContactWhenSetupWasInterruptedAfterActivation() {
        val context = composeRule.activity.applicationContext
        val preferences = context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
        val created = AccountSummaryFfi("first-run", "ab".repeat(32), true, false, false, true, false)
        val contact = "npub1friend"
        val contactHex = "cd".repeat(32)
        assertTrue(
            preferences
                .edit()
                .putString(WhiteNoiseAppState.ACTIVE_ACCOUNT_KEY, created.label)
                .putString(FirstRunChats.NICKNAME, "Cedar Wren")
                .putString(FirstRunChats.CREATED, created.label)
                .putString(FirstRunChats.CREATED_NAME, "Cedar Wren")
                .putString(FirstRunChats.PENDING_PROFILE, contact)
                .commit(),
        )
        val fixture =
            NotificationBootstrapTestFixture(
                context = context,
                accounts = listOf(created),
                initialActiveAccountRef = null,
                emitStartupNotification = false,
                accountIdHexResolver = { reference -> contactHex.takeIf { reference == contact } },
            )
        try {
            runBlocking { fixture.bootstrap() }
            val app = fixture.appState
            assertEquals(AppPhase.Ready, app.phase)
            assertEquals(created.label, app.activeAccountRef)
            assertEquals(contact, preferences.getString(FirstRunChats.PENDING_PROFILE, null))
            val profile = app.npub(contactHex)
            composeRule.setContent {
                WhiteNoiseTheme(darkTheme = false) {
                    EmptyChats(appState = app, onCreate = {}, onWelcome = {})
                }
            }
            composeRule.runOnIdle {
                assertEquals(profile, app.pendingProfileNpub)
                assertNull(app.firstRunChats.pendingProfile)
                assertNull(preferences.getString(FirstRunChats.PENDING_PROFILE, null))
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun welcomeRowsInviteOpenAndSearchFocusesOnce() {
        val activity = composeRule.activity
        val sharePackage = "test.invite.target"
        shadowOf(activity.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_SEND).setType("image/png"),
            ResolveInfo().apply {
                activityInfo =
                    ActivityInfo().apply {
                        applicationInfo = ApplicationInfo().apply { packageName = sharePackage }
                        packageName = sharePackage
                        name = "$sharePackage.ShareActivity"
                        exported = true
                    }
            },
        )
        val appState = topBarTestAppState(activity.applicationContext, "first-run", "ab".repeat(32))
        val opened = mutableListOf<WelcomeAction>()
        var searches = 0
        var launch: NewMessageFlowLaunch? = null
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                EmptyChats(
                    appState = appState,
                    onCreate = { searches++ },
                    onWelcome = { opened.add(it) },
                    onLaunch = { launch = it },
                )
            }
        }

        composeRule.onNodeWithText(activity.getString(R.string.new_message_invite_friend)).performClick()
        val activityShadow = shadowOf(activity)
        composeRule.waitUntil(10_000) { activityShadow.peekNextStartedActivity() != null }
        val chooser = activityShadow.nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = requireNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("image/png", send.type)
        assertEquals(activity.getString(R.string.invite_message), send.getStringExtra(Intent.EXTRA_TEXT))
        assertNotNull(send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))

        listOf(R.string.first_run_share_profile, R.string.first_run_edit_profile, R.string.first_run_connect_agent)
            .forEach { composeRule.onNodeWithText(activity.getString(it)).performClick() }
        composeRule.runOnIdle {
            val rows = listOf(WelcomeAction.ShareProfile, WelcomeAction.EditProfile, WelcomeAction.ConnectAgent)
            assertEquals(rows, opened)
        }

        composeRule.onNodeWithTag("welcome.search").performClick()
        composeRule.runOnIdle {
            assertEquals(1, searches)
            val focus = requireNotNull(launch).searchFocus
            assertTrue(focus.take())
            // The rebuilt search field after Back or scrolling does not take focus again.
            assertFalse(focus.take())
        }
    }
}
