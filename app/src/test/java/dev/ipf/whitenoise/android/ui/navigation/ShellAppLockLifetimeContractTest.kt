package dev.ipf.whitenoise.android.ui.navigation

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.espresso.Espresso
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.notifications.setAppLockScreenVisibleForTest
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.cacheMediaThumbnail
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.media.HTML_FILE_STILL_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.media.HTML_STILL_EDGE_PX
import dev.ipf.whitenoise.android.ui.group.GROUP_RELAYS_SCREEN_TAG
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the app shows again after it locks and unlocks. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w1280dp-h800dp-mdpi")
class ShellAppLockLifetimeContractTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Asserts every route audit this test drove found a well-formed stack and a matching saved section. */
    @get:Rule
    val routeAudit = ShellRouteAuditRule()
    private val app = MountedContractApp(composeRule)

    /** App Lock shields chats while the Main host is paused and presents authentication once that host resumes. */
    @Test
    fun platformUnlockWaitsForTheShellHostToResume() {
        var launches = 0
        val host =
            object : LifecycleOwner {
                override val lifecycle =
                    LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
            }
        app.withMountedApp(onRequestAppUnlock = { launches++ }, shellLifecycle = host) { fixture, _ ->
            composeRule.runOnIdle { host.lifecycle.currentState = Lifecycle.State.STARTED }
            app.lock(fixture.appState)
            composeRule.runOnIdle { assertEquals(0, launches) }

            composeRule.runOnIdle { host.lifecycle.currentState = Lifecycle.State.RESUMED }
            app.awaitCondition { launches == 1 }
            composeRule.runOnIdle { assertEquals(1, launches) }
        }
    }

    /** Under the lock nothing of the open conversation is composed and its controller is detached. */
    @Test fun anOpenConversationIsNotComposedUnderTheLockAndReturnsOnTheSameController() {
        app.withMountedApp(messageFixture()) { fixture, holder ->
            app.openTarget(fixture, holder)
            app.awaitCondition { app.reads(CONVERSATION_MESSAGE) }
            composeRule.onNode(hasSetTextAction()).assertExists()
            val opened = fixture.appState.attachedConversationControllers().single()
            app.lock(fixture.appState)
            assertFalse("no message may be composed under the lock", app.reads(CONVERSATION_MESSAGE))
            composeRule.onNode(hasSetTextAction()).assertDoesNotExist()
            assertFalse(app.shown(TARGET_ROW_PREFIX + fixture.target.groupIdHex))
            assertEquals(emptyList<Any>(), fixture.appState.attachedConversationControllers())
            assertEquals("the lock keeps the selection", fixture.target.groupIdHex, holder.selectedChat.value?.id)
            app.unlock(fixture.appState)
            app.awaitCondition { app.reads(CONVERSATION_MESSAGE) }
            assertSame(opened, fixture.appState.attachedConversationControllers().single())
            assertEquals(fixture.target.groupIdHex, holder.selectedChat.value?.id)
            composeRule.onNode(hasSetTextAction()).assertExists()
            app.systemBack()
            assertNull(holder.selectedChat.value)
            assertTrue(app.shown(TARGET_ROW_PREFIX + fixture.target.groupIdHex))
            assertFalse(composeRule.activity.isFinishing)
        }
    }

    /** Under the lock no still of an opened HTML file is composed. It is back with the chat. */
    @Test fun theStillOfAnHtmlFileIsNotComposedUnderTheLock() {
        val file = MediaDownloadIntegrationFixture.reference(0).copy(mediaType = "text/html", fileName = "page.html")
        val account = ConversationTimelineTestIds.ACCOUNT_REF
        val key = mediaCacheKey(account, ConversationTimelineTestIds.GROUP_ID, "ab".repeat(32), 0)
        app.withMountedApp(messageFixture(listOf(file))) { fixture, holder ->
            composeRule.runOnIdle {
                fixture.appState.cacheMediaThumbnail(key, createBitmap(768, 400), HTML_STILL_EDGE_PX)
            }
            app.openTarget(fixture, holder)
            app.awaitCondition { stillIsShown() }
            app.lock(fixture.appState)
            assertFalse("no still may be composed under the lock", stillIsShown())
            app.unlock(fixture.appState)
            app.awaitCondition { stillIsShown() }
        }
    }

    /**
     * Chat details are not composed under the lock and are open again after it, over the same conversation
     * controller. Back then returns to the conversation first and to the chat list second.
     */
    @Test fun chatDetailsReopenAfterTheLockOverTheSameController() {
        app.withMountedApp(messageFixture()) { fixture, holder ->
            app.openTarget(fixture, holder)
            app.awaitCondition { app.reads(CONVERSATION_MESSAGE) }
            val opened = fixture.appState.attachedConversationControllers().single()
            composeRule.onNode(conversationHeader()).performClick()
            app.awaitCondition { app.shown(DETAILS_TAG) }
            app.lock(fixture.appState)
            assertFalse("details may not be composed under the lock", app.shown(DETAILS_TAG))
            app.unlock(fixture.appState)
            assertTrue("chat details must be open again after unlocking", app.shown(DETAILS_TAG))
            assertFalse("details still cover the transcript", app.reads(CONVERSATION_MESSAGE))
            assertSame(opened, fixture.appState.attachedConversationControllers().single())
            app.systemBack()
            assertFalse("the first Back returns to the conversation", app.shown(DETAILS_TAG))
            assertTrue(app.reads(CONVERSATION_MESSAGE))
            assertEquals(fixture.target.groupIdHex, holder.selectedChat.value?.id)
            app.systemBack()
            assertNull("the second Back returns to the chat list", holder.selectedChat.value)
            assertFalse(composeRule.activity.isFinishing)
        }
    }

    /** Named lifetime change of checkpoint C (plan section 5, "Lifted screens"). */
    @Test fun theChatRelayScreenIsKeptByTheLockAsANamedLifetimeChange() {
        app.withMountedApp(messageFixture()) { fixture, holder ->
            app.openTarget(fixture, holder)
            app.awaitCondition { app.reads(CONVERSATION_MESSAGE) }
            val opened = fixture.appState.attachedConversationControllers().single()
            composeRule.onNode(conversationHeader()).performClick()
            app.awaitCondition { app.shown(DETAILS_TAG) }
            composeRule.onNodeWithTag("chat_info.group_management").performScrollTo().performClick()
            composeRule.onNodeWithTag(RELAYS_ROW_TAG).performScrollTo().performClick()
            app.awaitCondition { app.shown(GROUP_RELAYS_SCREEN_TAG) }
            assertFalse("the relay screen replaces the details list", app.shown(DETAILS_TAG))
            app.lock(fixture.appState)
            assertFalse(app.shown(GROUP_RELAYS_SCREEN_TAG))
            assertFalse(app.shown(DETAILS_TAG))
            app.unlock(fixture.appState)
            assertTrue("the relay screen is kept across the lock", app.shown(GROUP_RELAYS_SCREEN_TAG))
            assertFalse(app.shown(DETAILS_TAG))
            assertSame(opened, fixture.appState.attachedConversationControllers().single())
            app.systemBack()
            assertTrue("the first Back returns to chat details", app.shown(DETAILS_TAG))
            assertFalse(app.shown(GROUP_RELAYS_SCREEN_TAG))
            app.systemBack()
            assertFalse(app.shown(DETAILS_TAG))
            assertTrue("the second Back returns to the conversation", app.reads(CONVERSATION_MESSAGE))
            assertEquals(fixture.target.groupIdHex, holder.selectedChat.value?.id)
            app.systemBack()
            assertNull("the third Back returns to the chat list", holder.selectedChat.value)
            assertFalse(composeRule.activity.isFinishing)
        }
    }

    /** An open Settings screen is not composed under the lock and is open again after it. */
    @Test fun anOpenSettingsScreenReopensAfterTheLock() {
        app.withMountedApp { fixture, holder ->
            composeRule.runOnIdle { holder.restoreSection(MainSection.Settings, SettingsDetail.Appearance) }
            app.awaitCondition { app.shown(APPEARANCE_TAG) }
            app.lock(fixture.appState)
            assertFalse("Settings may not be composed under the lock", app.shown(APPEARANCE_TAG))
            assertEquals(MainSection.Settings.name, holder.sectionState.sectionName)
            assertEquals(SettingsDetail.Appearance.name, holder.sectionState.settingsDetailName)
            app.unlock(fixture.appState)
            assertTrue("the Settings screen must be open again after unlocking", app.shown(APPEARANCE_TAG))
            assertEquals(MainSection.Settings.name, holder.sectionState.sectionName)
            assertEquals(SettingsDetail.Appearance.name, holder.sectionState.settingsDetailName)
            app.systemBack()
            assertNull("the first Back returns to Settings home", holder.sectionState.settingsDetailName)
            assertEquals(MainSection.Settings.name, holder.sectionState.sectionName)
            assertTrue(app.shown(HEADER_PHOTO_TAG))
            app.systemBack()
            assertEquals(MainSection.Chats.name, holder.sectionState.sectionName)
            assertFalse(composeRule.activity.isFinishing)
        }
    }

    /** The profile opened from the Settings header photo locks while in edit mode with its photo menu open. */
    @Test fun theHeaderPhotoProfileKeepsEditModeButNotItsPhotoMenuAcrossTheLock() {
        app.withMountedApp { fixture, holder ->
            composeRule.runOnIdle { holder.restoreSection(MainSection.Settings) }
            app.awaitCondition { app.shown(HEADER_PHOTO_TAG) }
            composeRule.onNodeWithTag(HEADER_PHOTO_TAG).performClick()
            app.awaitCondition { labelled(R.string.choose_photos) }
            assertEquals(ProfileControls(menu = true, save = true, edit = false), profileControls())
            app.lock(fixture.appState)
            assertEquals("no profile control is composed under the lock", NOTHING, profileControls())
            app.unlock(fixture.appState)
            assertEquals("edit mode returns without the photo menu", EDITING, profileControls())
            assertEquals(SettingsDetail.Profile.name, holder.sectionState.settingsDetailName)
            app.systemBack()
            assertEquals("the first Back leaves edit mode", READING, profileControls())
            assertEquals(SettingsDetail.Profile.name, holder.sectionState.settingsDetailName)
            app.systemBack()
            assertNull("the second Back skips the Account screen", holder.sectionState.settingsDetailName)
            assertEquals(MainSection.Settings.name, holder.sectionState.sectionName)
            assertTrue(app.shown(HEADER_PHOTO_TAG))
            app.systemBack()
            assertEquals(MainSection.Chats.name, holder.sectionState.sectionName)
            assertFalse(composeRule.activity.isFinishing)
        }
    }

    /** Which of the profile's photo menu, Save and Edit controls are composed. */
    private fun profileControls() =
        ProfileControls(
            menu = labelled(R.string.choose_photos),
            save = labelled(R.string.save),
            edit = labelled(R.string.edit),
        )

    /** True while a node reading exactly the string [resId] is composed in any window, popups included. */
    private fun labelled(resId: Int): Boolean {
        val label = composeRule.activity.getString(resId)
        return composeRule.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun stillIsShown() =
        composeRule
            .onAllNodesWithTag(HTML_FILE_STILL_TEST_TAG, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .isNotEmpty()

    /** A fixture whose target conversation holds one message with [files] and text no other surface carries. */
    private fun messageFixture(files: List<MediaAttachmentReferenceFfi> = emptyList()): ReturnFixture {
        val message =
            timelineRecord("ab".repeat(32), 1uL).copy(
                groupIdHex = ConversationTimelineTestIds.GROUP_ID,
                plaintext = CONVERSATION_MESSAGE,
                media = MessageAttachments.acceptedOutcomes(files),
            )
        return ReturnFixture(timelineScripts = listOf(ScriptedConversationTimelineSubscription(timelinePage(message))))
    }

    /** The conversation header, the one clickable heading on the conversation, which opens its details. */
    private fun conversationHeader() = hasClickAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)

    /** The profile screen's controls that tell its photo menu, edit mode and read mode apart. */
    private data class ProfileControls(
        val menu: Boolean,
        val save: Boolean,
        val edit: Boolean,
    )

    private companion object {
        val EDITING = ProfileControls(menu = false, save = true, edit = false)
        val READING = ProfileControls(menu = false, save = false, edit = true)
        val NOTHING = ProfileControls(menu = false, save = false, edit = false)
        const val TARGET_ROW_PREFIX = "chat.row."
        const val APPEARANCE_TAG = "appearance.colors.group"
        const val CONVERSATION_MESSAGE = "locked conversation only message"
        const val DETAILS_TAG = "chat_info.list"
        const val RELAYS_ROW_TAG = "chat_info.relays"
        const val HEADER_PHOTO_TAG = "settings.active_profile_avatar"
        val COMPACT_WIDTH = 660.dp
        const val APPEARANCE_COLORS_TAG = "appearance.colors.group"
    }

    /** Asserts every route audit this test drove found a well-formed stack and a matching saved section. */
    private val shell = MountedContractShell(composeRule)

    /** Under the lock the Settings screen is not composed and Back does not reach it; unlocking shows it as it was. */
    @Test fun underTheLockSettingsComposesNothingAndIgnoresBack() {
        shell.withMountedShell(mutableStateOf(COMPACT_WIDTH)) { fixture, holder ->
            composeRule.runOnIdle { holder.restoreSection(MainSection.Settings, SettingsDetail.Appearance) }
            shell.awaitCondition { appearanceComposed() }
            composeRule.runOnIdle { fixture.appState.setAppLockScreenVisibleForTest(true) }
            shell.settle()
            assertFalse("nothing of the Settings screen is composed under the lock", appearanceComposed())
            Espresso.pressBackUnconditionally()
            shell.settle()
            assertEquals(
                "a Back under the lock must not move the Settings screen behind it",
                SettingsDetail.Appearance.name,
                holder.sectionState.settingsDetailName,
            )
            composeRule.runOnIdle { fixture.appState.setAppLockScreenVisibleForTest(false) }
            shell.awaitCondition { appearanceComposed() }
            assertTrue(appearanceComposed())
        }
    }

    /** True while the Appearance screen's own colours group is composed, which no other screen has. */
    private fun appearanceComposed(): Boolean {
        val nodes = composeRule.onAllNodes(hasTestTag(APPEARANCE_COLORS_TAG), useUnmergedTree = true)
        return nodes.fetchSemanticsNodes().isNotEmpty()
    }
}
