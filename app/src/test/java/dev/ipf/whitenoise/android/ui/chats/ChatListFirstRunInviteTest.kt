package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.FirstRunChats
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.conversation.topBarTestAppState
import dev.ipf.whitenoise.android.ui.setUiOtherContent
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
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ChatListFirstRunInviteTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** A queued action waits for ownership before it can run on Chats. */
    @Test fun welcomeRunsAQueuedActionOnlyOnceTheCreatedAccountOpens() {
        val appState = topBarTestAppState(composeRule.activity.applicationContext, "first-run", "ab".repeat(32))
        val opened = mutableListOf<WelcomeAction>()
        // A row tapped on first launch before the account existed waits for the account setup created.
        appState.firstRunChats.queue(WelcomeAction.ShareProfile.name)
        composeRule.setUiOtherContent(darkTheme = false) {
            FirstRunTapEffect(appState, { opened.add(it) }, { true }, {}, {})
            EmptyChats(appState = appState, onCreate = {}, onWelcome = { opened.add(it) })
        }
        composeRule.runOnIdle {
            assertEquals(emptyList<WelcomeAction>(), opened)
            assertEquals(WelcomeAction.ShareProfile.name, appState.firstRunChats.pendingAction)
        }
        runBlocking { appState.firstRunChats.recordCreated("first-run", "Apricot Heron") }
        composeRule.runOnIdle {
            assertEquals(listOf(WelcomeAction.ShareProfile), opened)
            assertNull(appState.firstRunChats.pendingAction)
        }
        composeRule.onNodeWithText("Your account is ready").assertExists()
        composeRule.onNodeWithText("Apricot Heron", substring = true).assertExists()
    }

    /** A populated list still opens the saved contact when the restored account's Chats becomes available. */
    @Test fun coldStartOpensTheSavedContactEvenWhenAChatHasArrived() {
        val context = composeRule.activity.applicationContext
        val preferences = context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
        val created = UiOtherFixtures.account("first-run", "ab".repeat(32))
        val contact = "npub1friend"
        val contactHex = "cd".repeat(32)
        val group = "ef".repeat(32)
        val chatTitle = "An incoming conversation"
        saveInterruptedSetup(preferences, created.label, contact)
        val fixture =
            NotificationBootstrapTestFixture(
                context = context,
                accounts = listOf(created),
                initialActiveAccountRef = null,
                chatListRows = listOf(chatRow(group).copy(title = chatTitle)),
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
            val controller = ChatsController(app)
            try {
                assertEquals(group, controller.items.single().id)
                app.attachChatsController(controller)
                val chatsActive = mutableStateOf(false)
                renderChats(app, controller) { chatsActive.value }
                composeRule.onNodeWithText(chatTitle).assertIsDisplayed()
                composeRule.runOnIdle {
                    assertNull(app.pendingProfileNpub)
                    assertEquals(contact, preferences.getString(FirstRunChats.PENDING_PROFILE, null))
                    chatsActive.value = true
                }
                composeRule.waitUntil(5_000) {
                    ShadowLooper.idleMainLooper()
                    app.pendingProfileNpub == profile
                }
                composeRule.runOnIdle {
                    assertEquals(profile, app.pendingProfileNpub)
                    assertNull(app.firstRunChats.pendingProfile)
                    assertNull(preferences.getString(FirstRunChats.PENDING_PROFILE, null))
                }
            } finally {
                app.attachChatsController(null)
                controller.onCleared()
            }
        } finally {
            fixture.close()
        }
    }

    /** A cold retry opens the picker once, without requiring contacts or adding New Message to the back stack. */
    @Test fun groupShortcutSurvivesRetryAndRelaunchAndReturnsToChats() {
        val context = composeRule.activity.applicationContext
        val preferences = context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
        val created = UiOtherFixtures.account("first-run", "ab".repeat(32))
        runBlocking {
            val setup = FirstRunChats(preferences)
            setup.prepare(freshInstall = true) { "Cedar Wren" }
            setup.queue(WelcomeAction.CreateGroup.name)
            assertFalse(setup.connect { error("Offline") })

            val retry = FirstRunChats(preferences)
            retry.prepare(freshInstall = false) { error("Expected the saved name") }
            assertTrue(retry.failed)
            assertEquals(WelcomeAction.CreateGroup.name, retry.pendingAction)
            assertTrue(retry.connect { retry.recordCreated(created.label, it) })
        }

        NotificationBootstrapTestFixture(
            context = context,
            accounts = listOf(created),
            emitStartupNotification = false,
        ).use { fixture ->
            runBlocking { fixture.bootstrap() }
            val app = fixture.appState
            val controller = ChatsController(app)
            try {
                app.attachChatsController(controller)
                renderChats(app, controller) { true }
                composeRule.onNodeWithTag("new_group.screen").assertIsDisplayed()
                composeRule.onNodeWithTag("new_group.continue").assertIsEnabled()
                composeRule.onNodeWithTag("new_message.screen").assertDoesNotExist()
                composeRule.runOnIdle {
                    assertNull(app.firstRunChats.pendingAction)
                    assertNull(preferences.getString(FirstRunChats.PENDING_ACTION, null))
                }
                composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
                composeRule.onNodeWithTag("new_group.screen").assertDoesNotExist()
                composeRule.onNodeWithTag("new_message.screen").assertDoesNotExist()
                composeRule.onNodeWithTag("welcome.search").assertIsDisplayed()
            } finally {
                app.attachChatsController(null)
                controller.onCleared()
            }
        }
    }

    private fun renderChats(
        app: WhiteNoiseAppState,
        controller: ChatsController,
        chatsActive: () -> Boolean,
    ) {
        composeRule.setUiOtherContent(darkTheme = false) {
            ChatsScreen(
                app,
                controller,
                onOpenSettings = {},
                onOpenGroup = { _, _, _, _ -> },
                onWelcome = {},
                chatsActive = chatsActive,
            )
        }
    }

    private fun saveInterruptedSetup(
        preferences: SharedPreferences,
        account: String,
        contact: String,
    ) {
        assertTrue(
            preferences
                .edit()
                .putString(WhiteNoiseAppState.ACTIVE_ACCOUNT_KEY, account)
                .putString(FirstRunChats.NICKNAME, "Cedar Wren")
                .putString(FirstRunChats.CREATED, account)
                .putString(FirstRunChats.CREATED_NAME, "Cedar Wren")
                .putString(FirstRunChats.PENDING_PROFILE, contact)
                .commit(),
        )
    }

    @Test fun welcomeRowsInviteOpenAndSearchFocusesOnce() {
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
        composeRule.setUiOtherContent(darkTheme = false) {
            EmptyChats(
                appState = appState,
                onCreate = { searches++ },
                onWelcome = { opened.add(it) },
                onLaunch = { launch = it },
            )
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
