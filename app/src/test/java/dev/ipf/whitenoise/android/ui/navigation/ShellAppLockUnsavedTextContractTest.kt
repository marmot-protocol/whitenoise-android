package dev.ipf.whitenoise.android.ui.navigation

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.emptyTimelinePage
import dev.ipf.whitenoise.android.state.openGroupEdit
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.translation.ComposerTranslationEdit
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_EDIT_CANCEL_TAG
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/** Text typed in an editor is hidden by the lock screen and is there again, in the same editor, after unlocking. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w1280dp-h800dp-mdpi")
class ShellAppLockUnsavedTextContractTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Asserts every route audit this test drove found a well-formed stack and a matching saved section. */
    @get:Rule
    val routeAudit = ShellRouteAuditRule()
    private val app = MountedContractApp(composeRule)
    private val shell = MountedContractShell(composeRule)

    /** All four typed profile fields come back in edit mode. */
    @Test fun typedProfileFieldsReturnAfterTheLock() {
        app.withMountedApp { fixture, holder ->
            composeRule.runOnIdle { holder.restoreSection(MainSection.Settings, SettingsDetail.Profile) }
            app.awaitCondition { app.shown(PROFILE_EDIT_TAG) }
            composeRule.onNodeWithTag(PROFILE_EDIT_TAG).performClick()
            PROFILE_FIELDS.forEach { (tag, typed) ->
                composeRule.onNodeWithTag(tag).performScrollTo().performTextReplacement(typed)
            }
            app.lock(fixture.appState)
            PROFILE_FIELDS.values.forEach { assertFalse("$it is hidden by the lock", app.reads(it)) }
            app.unlock(fixture.appState)
            PROFILE_FIELDS.values.forEach { assertTrue("$it returns after unlocking", app.reads(it)) }
        }
    }

    /** The group editor is open again with its description, and Back still discards the edit. */
    @Test fun typedGroupDescriptionReturnsAfterTheLock() {
        app.withMountedApp(messageFixture()) { fixture, holder ->
            app.openTarget(fixture, holder)
            openGroupEditor(app::awaitCondition)
            descriptionField().performTextReplacement(TYPED)
            app.lock(fixture.appState)
            assertFalse("the description is hidden by the lock", app.reads(TYPED))
            app.unlock(fixture.appState)
            assertTrue("the editor returns with the typed description", app.reads(TYPED))
            app.systemBack()
            assertTrue("Back returns to chat details", app.shown(DETAILS_TAG))
            composeRule.onNode(hasText(GROUP_NAME) and hasClickAction()).performClick()
            app.awaitCondition { !app.shown(DETAILS_TAG) }
            assertFalse("leaving the editor drops the draft", app.reads(TYPED))
        }
    }

    /** Activity recreation keeps the group editor and its description as the lock does. */
    @Test fun typedGroupDescriptionReturnsAfterRecreation() {
        shell.withMountedShell(mutableStateOf(660.dp), messageFixture()) { fixture, holder ->
            shell.openTarget(fixture, holder)
            openGroupEditor(shell::awaitCondition)
            descriptionField().performTextReplacement(TYPED)
            shell.recreate()
            assertTrue("the editor returns with the typed description", app.reads(TYPED))
        }
    }

    /** A new system language recreates the screen but keeps the open conversation, so nothing it holds is lost. */
    @Test fun typedConversationEditsReturnInANewLanguage() {
        val spanish = Configuration(composeRule.activity.resources.configuration)
        spanish.setLocale(Locale.forLanguageTag("es"))
        val translated = composeRule.activity.createConfigurationContext(spanish).resources
        // A plain field, so only the recreated composition reads the new language, as with a recreated Activity.
        var changed = false
        val fixture = messageFixture()
        shell.withMountedShell(
            width = mutableStateOf(660.dp),
            fixture = fixture,
            shell = { holder ->
                CompositionLocalProvider(
                    LocalConfiguration provides if (changed) spanish else LocalConfiguration.current,
                    LocalResources provides if (changed) translated else LocalResources.current,
                ) { MainShell(appState = fixture.appState, stateHolder = holder) }
            },
        ) { _, holder ->
            shell.openTarget(fixture, holder)
            shell.awaitCondition { app.reads(MESSAGE_TEXT) }
            val original = fixture.appState.attachedConversationControllers().single()
            beginEdit(original)
            composeRule.onNode(hasSetTextAction()).performTextReplacement(REVISION)
            openGroupEditor(shell::awaitCondition)
            descriptionField().performTextReplacement(TYPED)
            changed = true
            shell.recreate()
            assertSame(original, fixture.appState.attachedConversationControllers().single())
            assertTrue("the group editor returns with its description", app.reads(TYPED))
            app.systemBack()
            app.systemBack()
            composeRule.onNode(hasSetTextAction() and hasText(REVISION)).assertExists()
        }
    }

    /**
     * A sent message's revision comes back while it is still being edited. Cancelling drops it and returns the
     * ordinary draft, so editing the same message again starts from its published text.
     */
    @Test fun typedMessageRevisionReturnsAfterTheLockAndIsDroppedByCancel() {
        app.withMountedApp(messageFixture()) { fixture, holder ->
            app.openTarget(fixture, holder)
            app.awaitCondition { app.reads(MESSAGE_TEXT) }
            composeRule.onNode(hasSetTextAction()).performTextReplacement(ORDINARY_DRAFT)
            val controller = fixture.appState.attachedConversationControllers().single()
            beginEdit(controller)
            composeRule.onNode(hasSetTextAction()).performTextReplacement(TYPED)
            app.lock(fixture.appState)
            assertFalse("the revision is hidden by the lock", app.reads(TYPED))
            app.unlock(fixture.appState)
            app.awaitCondition { app.shown(COMPOSER_EDIT_CANCEL_TAG) }
            composeRule.onNode(hasSetTextAction() and hasText(TYPED)).assertExists()
            composeRule.onNodeWithTag(COMPOSER_EDIT_CANCEL_TAG).performClick()
            app.settle()
            composeRule.onNode(hasSetTextAction() and hasText(ORDINARY_DRAFT)).assertExists()
            beginEdit(controller)
            composeRule.onNode(hasSetTextAction() and hasText(MESSAGE_TEXT)).assertExists()
        }
    }

    /**
     * A translation edited by hand is hidden by the lock and is ready to send again after unlocking, because its
     * original came back unchanged.
     */
    @Test fun anEditedTranslationReturnsAfterTheLock() {
        app.withMountedApp(messageFixture()) { fixture, holder ->
            app.openTarget(fixture, holder)
            app.awaitCondition { app.reads(MESSAGE_TEXT) }
            composeRule.onNode(hasSetTextAction()).performTextReplacement(ORDINARY_DRAFT)
            keepEditedTranslation(fixture.appState.attachedConversationControllers().single())
            app.lock(fixture.appState)
            assertFalse("the edit is hidden by the lock", app.reads(TYPED))
            app.unlock(fixture.appState)
            app.awaitCondition { app.shown(TRANSLATION_TAG) }
            composeRule.onNode(hasTestTag(TRANSLATION_TAG) and hasText(TYPED)).assertExists()
            composeRule.onNode(hasSetTextAction() and hasText(ORDINARY_DRAFT)).assertExists()
            assertTrue("the edit still matches its original", app.reads("Will send"))
        }
    }

    /** Another chat neither shows the edited translation nor opens in translate mode. */
    @Test fun anEditedTranslationStaysOutOfAnotherChat() {
        val scripts = List(4) { ScriptedConversationTimelineSubscription(emptyTimelinePage()) }
        val chats = ReturnFixture(timelineScripts = scripts, distinctGroupsPerRow = true)
        shell.withMountedShell(width = mutableStateOf(1280.dp), fixture = chats) { fixture, holder ->
            shell.openTarget(fixture, holder)
            keepEditedTranslation(fixture.appState.attachedConversationControllers().single())
            shell.recreate()
            shell.awaitCondition { app.reads(TYPED) }
            composeRule.onNodeWithTag("chat.row.${fixture.rows.first().groupIdHex}").performClick()
            shell.awaitCondition { holder.selectedChat.value?.id == fixture.rows.first().groupIdHex }
            shell.settle()
            assertFalse(app.reads(TYPED))
            assertFalse(app.shown(TRANSLATION_TAG))
        }
    }

    /** Leaving a chat ends its controller. Opening it again shows the original and its edited translation together. */
    @Test fun anEditedTranslationReturnsWhenItsChatIsOpenedAgain() {
        val scripts = List(4) { ScriptedConversationTimelineSubscription(emptyTimelinePage()) }
        // Too narrow for the list beside the chat, so Back leaves the chat.
        shell.withMountedShell(mutableStateOf(660.dp), ReturnFixture(timelineScripts = scripts)) { fixture, holder ->
            shell.openTarget(fixture, holder)
            val left = fixture.appState.attachedConversationControllers().single()
            val draft = TextFieldValue(ORDINARY_DRAFT)
            val account = checkNotNull(left.boundAccountRef)
            composeRule.runOnIdle { fixture.appState.setDraft(account, fixture.target.groupIdHex, draft) }
            keepEditedTranslation(left)
            app.systemBack()
            shell.awaitCondition { holder.selectedChat.value == null }
            shell.settle()
            shell.awaitCondition { left !in fixture.appState.attachedConversationControllers() }
            shell.openTarget(fixture, holder)
            shell.awaitCondition { app.shown(TRANSLATION_TAG) }
            assertNotSame(left, fixture.appState.attachedConversationControllers().single())
            composeRule.onNode(hasTestTag(TRANSLATION_TAG) and hasText(TYPED)).assertExists()
            composeRule.onNode(hasSetTextAction() and hasText(ORDINARY_DRAFT)).assertExists()
        }
    }

    /** Leaves [controller] with a translation of the ordinary draft that the person edited. */
    private fun keepEditedTranslation(controller: ConversationController) {
        composeRule.runOnIdle {
            controller.unsavedEdits.translation = ComposerTranslationEdit(ORDINARY_DRAFT, "de", TYPED)
        }
    }

    /**
     * Details that close another way, here while a sign-out holds them, take the open editor with them, so opening
     * details later does not bring an abandoned edit back.
     */
    @Test fun aGroupEditIsDroppedWhenDetailsCloseAnotherWay() {
        app.withMountedApp(messageFixture()) { fixture, holder ->
            app.openTarget(fixture, holder)
            openGroupEditor(app::awaitCondition)
            descriptionField().performTextReplacement(TYPED)
            composeRule.runOnIdle { fixture.appState.signOutInProgress = true }
            app.awaitCondition { !app.reads(TYPED) }
            app.systemBack()
            composeRule.runOnIdle { fixture.appState.signOutInProgress = false }
            app.awaitCondition { app.reads(MESSAGE_TEXT) }
            composeRule.onNode(conversationHeader()).performClick()
            app.settle()
            assertTrue("reopened details show their overview", app.shown(DETAILS_TAG))
            assertFalse(app.reads(TYPED))
        }
    }

    /**
     * Leaving for another chat and coming back before the transition ends reuses the conversation, but with its
     * details closed, so the abandoned group edit is dropped.
     */
    @Test fun aGroupEditIsDroppedWhenItsChatIsReopenedDuringTheTransition() {
        val scripts = List(4) { ScriptedConversationTimelineSubscription(emptyTimelinePage()) }
        val chats = ReturnFixture(timelineScripts = scripts, distinctGroupsPerRow = true)
        shell.withMountedShell(width = mutableStateOf(1280.dp), fixture = chats) { fixture, holder ->
            shell.openTarget(fixture, holder)
            val controller = fixture.appState.attachedConversationControllers().single()
            composeRule.onNode(conversationHeader()).performClick()
            shell.awaitCondition { app.shown(DETAILS_TAG) }
            composeRule.runOnIdle { controller.openGroupEdit().description.setTextAndPlaceCursorAtEnd(TYPED) }
            shell.awaitCondition { app.reads(TYPED) }
            composeRule.mainClock.autoAdvance = false
            listOf(fixture.rows.first(), fixture.target).forEach { row ->
                composeRule.onNodeWithTag("chat.row.${row.groupIdHex}").performClick()
                repeat(3) { composeRule.mainClock.advanceTimeByFrame() }
                assertEquals(row.groupIdHex, holder.selectedChat.value?.id)
            }
            composeRule.mainClock.autoAdvance = true
            shell.settle()
            assertTrue("the quick return reuses it", controller in fixture.appState.attachedConversationControllers())
            assertNull(controller.unsavedEdits.group)
            assertFalse(app.reads(TYPED))
        }
    }

    /** Losing the right to edit the group closes the open editor and drops its text. */
    @Test fun aGroupEditIsDroppedWhenItsEditorIsNoLongerAnAdmin() {
        app.withMountedApp(messageFixture()) { fixture, holder ->
            app.openTarget(fixture, holder)
            openGroupEditor(app::awaitCondition)
            descriptionField().performTextReplacement(TYPED)
            val controller = fixture.appState.attachedConversationControllers().single()
            composeRule.runOnIdle { controller.group = controller.group.copy(admins = listOf("ab".repeat(32))) }
            app.awaitCondition { app.shown(DETAILS_TAG) }
            assertFalse(app.reads(TYPED))
            assertNull(controller.unsavedEdits.group)
        }
    }

    /** Edits the fixture's one message through the owner its Edit action calls. */
    private fun beginEdit(controller: ConversationController) {
        composeRule.runOnIdle { controller.beginMessageEdit(MESSAGE_ID) }
        app.awaitCondition { app.shown(COMPOSER_EDIT_CANCEL_TAG) }
    }

    /** Opens the target chat's details and its editor from the group name. */
    private fun openGroupEditor(await: (() -> Boolean) -> Unit) {
        await { app.reads(MESSAGE_TEXT) || app.shown(COMPOSER_EDIT_CANCEL_TAG) }
        composeRule.onNode(conversationHeader()).performClick()
        await { app.shown(DETAILS_TAG) }
        composeRule.onNode(hasText(GROUP_NAME) and hasClickAction()).performClick()
        await { !app.shown(DETAILS_TAG) }
    }

    /** The conversation header, the one clickable heading on the conversation, which opens its details. */
    private fun conversationHeader() = hasClickAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)

    /** The group editor's second text field. */
    private fun descriptionField() = composeRule.onAllNodes(hasSetTextAction())[1]

    /** A conversation with one own message to edit. */
    private fun messageFixture(): ReturnFixture {
        val message =
            timelineRecord(MESSAGE_ID, 1uL, MESSAGE_TEXT)
                .copy(direction = "sent", sender = ConversationTimelineTestIds.ACCOUNT_ID)
        return ReturnFixture(timelineScripts = listOf(ScriptedConversationTimelineSubscription(timelinePage(message))))
    }

    private companion object {
        const val PROFILE_EDIT_TAG = "profile.edit"
        const val TRANSLATION_TAG = "composer.translation.text"
        const val DETAILS_TAG = "chat_info.list"
        const val GROUP_NAME = "Timeline group"
        const val MESSAGE_TEXT = "published text of the edited message"
        const val ORDINARY_DRAFT = "ordinary draft"
        const val TYPED = "typed before the lock"
        const val REVISION = "revised message text"
        val MESSAGE_ID = ConversationTimelineTestIds.MESSAGE_A
        val PROFILE_FIELDS =
            mapOf(
                "profile.name_field" to "typed name",
                "profile.address_field" to "typed@example.com",
                "profile.lightning_field" to "typed@wallet.example",
                "profile.about_field" to "typed biography",
            )
    }
}
