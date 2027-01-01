package dev.ipf.whitenoise.android.ui.navigation

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.hardware.biometrics.BiometricManager
import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.notifications.NotificationNavigation
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.NotificationTargetKind
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.share.ShareRequest
import dev.ipf.whitenoise.android.state.AppLockDelay
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.HeaderShortcut
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.state.updateHeaderShortcutsForDevice
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_HEADER_SEARCH_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_RESIZE_GESTURE_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.DICTATION_KEPT_RECORDING_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleRowTestTag
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import org.robolectric.shadows.ShadowDialog

/** The screen someone sees after they came back. */
internal enum class DictationReturnLanding { OriginChat, OtherChat, ChatList }

/**
 * What can cover a chat, one of every kind: a window over the shell that a link or another app opens, a page in
 * place of the whole shell, a page in place of the transcript and a bar in place of the composer.
 */
internal enum class DictationReturnCover { Profile, SharePicker, NewGroup, Details, Search }

/** What changes the window in front of someone. */
internal enum class DictationReturnChange { Rotation, NewActivity }

internal const val DICTATION_RETURN_GLANCE_MILLIS = 300L
internal val DICTATION_RETURN_OTHER_ACCOUNT = UiOtherFixtures.account("return-notice-other", "a1".repeat(32))

private const val DICTATION_RETURN_OPENS = 8
private const val DICTATION_RETURN_SETTLE_ROUNDS = 3
private const val DICTATION_RETURN_SETTLE_MILLIS = 1_000L
private const val DICTATION_RETURN_WAIT_MILLIS = 10_000L
private const val DICTATION_RETURN_SHARE = "dictation-return-share"
private const val DICTATION_RETURN_NOTIFICATION_KEY = "dictation-return-notification"
private val DICTATION_RETURN_MESSAGE =
    timelineRecord("cd".repeat(32), 1uL)
        .copy(groupIdHex = ConversationTimelineTestIds.GROUP_ID, plaintext = "a message")

/** Leaves the app from every screen, lets a dictation fail meanwhile and checks where [wayBack] ends. */
internal fun ComposeTestRule.everyDictationReturnLanding(
    lockDelay: AppLockDelay? = null,
    wayBack: (DictationReturnVisit) -> Unit,
) {
    for (landing in DictationReturnLanding.entries) {
        dictationReturnVisit("back in $landing", landing, lockDelay) { visit ->
            wayBack(visit)
            visit.assertMentioned(landing)
        }
    }
}

/**
 * Opens the app on [before], with [cover] over it, leaves it and lets a dictation of
 * [DictationReturnLanding.OriginChat] fail before [exercise].
 */
internal fun ComposeTestRule.dictationReturnVisit(
    label: String,
    before: DictationReturnLanding,
    lockDelay: AppLockDelay? = null,
    cover: DictationReturnCover? = null,
    exercise: (DictationReturnVisit) -> Unit,
) {
    val context = ApplicationProvider.getApplicationContext<WhiteNoiseApplication>()
    val fixture =
        ReturnFixture(
            additionalAccounts = listOf(DICTATION_RETURN_OTHER_ACCOUNT),
            timelineScripts =
                List(DICTATION_RETURN_OPENS) {
                    ScriptedConversationTimelineSubscription(timelinePage(DICTATION_RETURN_MESSAGE))
                },
            distinctGroupsPerRow = true,
        )
    val seededBootstrap = CompletableDeferred<Unit>()
    seedDictationReturn(fixture.appState, seededBootstrap)
    ContractShellTestApplication.fixtureAppState = fixture.appState
    try {
        withGlobalSnapshotApply {
            val visit = DictationReturnVisit(this, label, fixture, context)
            try {
                visit.open(before, lockDelay)
                cover?.let(visit::cover)
                visit.leave()
                visit.loseADictation()
                exercise(visit)
            } finally {
                visit.close()
            }
        }
    } finally {
        seededBootstrap.complete(Unit)
        context.mainShellProcessState.release()
        ContractShellTestApplication.fixtureAppState = null
    }
}

/** One launch of the production Activity and every notice about a waiting recording it published. */
internal class DictationReturnVisit(
    private val composeRule: ComposeTestRule,
    private val label: String,
    private val fixture: ReturnFixture,
    private val context: WhiteNoiseApplication,
) {
    val app: WhiteNoiseAppState = fixture.appState
    private val mentions = mutableSetOf<Long>()
    private val observer =
        Snapshot.registerApplyObserver { _, _ ->
            app.transientNotice
                ?.takeIf { it.title == AppText.Resource(R.string.dictation_recovery_title) }
                ?.let { mentions += it.id }
        }
    private lateinit var activity: ActivityController<MainActivity>
    private var inFront = true

    /** Launches the app on [screen] and turns App Lock on when the case needs it. */
    fun open(
        screen: DictationReturnLanding,
        lockDelay: AppLockDelay?,
    ) {
        val launch =
            if (screen == DictationReturnLanding.ChatList) Intent(context, MainActivity::class.java) else tapOn(screen)
        activity = Robolectric.buildActivity(MainActivity::class.java, launch).setup()
        composeRule.runOnIdle { app.setAppInForeground(true) }
        awaitScreen(screen)
        if (lockDelay == null) return
        val biometrics = context.getSystemService(BiometricManager::class.java)
        Shadow.extract<ShadowBiometricManager>(biometrics).setCanAuthenticate(true)
        composeRule.runOnIdle {
            app.appLock.updateDelay(lockDelay)
            app.appLock.updateRequired(true)
        }
        awaitCondition("App Lock never turned on") { app.appLock.required && !app.appLock.evaluationPending }
        composeRule.runOnIdle { app.appLock.markUnlockSucceeded() }
        settle()
    }

    /** Another app comes to the front. */
    fun leave() {
        activity.pause().stop()
        inFront = false
        app.setAppInForeground(false)
        settle()
    }

    /** The app comes to the front for [look], by way of [tap] when a notification opened it. */
    fun comeBack(
        tap: Intent? = null,
        look: Long = DICTATION_RETURN_SETTLE_MILLIS,
    ) {
        activity.restart().start()
        inFront = true
        app.setAppInForeground(true)
        tap?.let(activity::newIntent)
        activity.resume()
        focusTopWindow()
        settle(look)
    }

    /** Turns the phone, or makes the Activity anew, while the app is in front. */
    fun apply(change: DictationReturnChange) {
        val before = activity.get()
        val turned = Configuration(before.resources.configuration)
        turned.orientation = Configuration.ORIENTATION_LANDSCAPE
        turned.screenWidthDp = before.resources.configuration.screenHeightDp
        turned.screenHeightDp = before.resources.configuration.screenWidthDp
        if (change == DictationReturnChange.Rotation) activity.configurationChange(turned) else activity.recreate()
        assertEquals("$label: the same Activity", change == DictationReturnChange.Rotation, before === activity.get())
        settle(DICTATION_RETURN_GLANCE_MILLIS)
    }

    /** Opens what [tap] points at while the app is already in front. */
    fun follow(tap: Intent) {
        activity.newIntent(tap)
        settle()
    }

    /** Opens [cover] over the current screen the way the app does. */
    fun cover(cover: DictationReturnCover) {
        when (cover) {
            DictationReturnCover.Profile ->
                composeRule.runOnIdle { app.presentProfile(DICTATION_RETURN_OTHER_ACCOUNT.label) }
            DictationReturnCover.SharePicker -> composeRule.runOnIdle { offerShare() }
            DictationReturnCover.NewGroup -> {
                cover(DictationReturnCover.Profile)
                tap(hasTestTag("person_profile.groups_hub"))
                tap(hasTestTag("person_profile.start_group"))
            }
            DictationReturnCover.Details -> tap(opensChatInfo())
            DictationReturnCover.Search -> {
                composeRule.runOnIdle { app.updateHeaderShortcutsForDevice(listOf(HeaderShortcut.Search)) }
                tap(hasTestTag(CONVERSATION_HEADER_SEARCH_TAG))
            }
        }
        settle()
        assertTrue("$label: $cover covers nothing", windowOnTop() || composerCount() == 0)
    }

    /** Holds the message in front until its menu is open, and stays longer than a look at the card takes. */
    fun openMessageMenu() {
        val message = composeRule.onNodeWithTag(messageBubbleRowTestTag(DICTATION_RETURN_MESSAGE.messageIdHex))
        message.performTouchInput { longClick() }
        repeat(DICTATION_RETURN_SETTLE_ROUNDS) { settle() }
        assertTrue("$label: no menu over the shell", activity.get().hardwareShortcuts.screenCovered)
        assertFalse("$label: a window of its own", windowOnTop())
    }

    /** Closes [cover] again. */
    fun uncover(cover: DictationReturnCover) {
        when (cover) {
            DictationReturnCover.Profile -> composeRule.runOnIdle { app.clearPresentedProfile() }
            DictationReturnCover.SharePicker ->
                composeRule.runOnIdle {
                    activity.get().mainShellStateHolder.clearPendingShareRequest(DICTATION_RETURN_SHARE)
                }
            else -> Espresso.pressBack()
        }
        settle()
    }

    /** The title of a chat, which a tap opens the chat info from. */
    private fun opensChatInfo(): SemanticsMatcher {
        val label = context.getString(R.string.details)
        return SemanticsMatcher("a click for $label") { node ->
            node.config.getOrNull(SemanticsActions.OnClick)?.label == label
        }
    }

    /** Clicks the one node that matches, once it is there. */
    private fun tap(matcher: SemanticsMatcher) {
        awaitCondition("nothing to tap for ${matcher.description}") {
            composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodes(matcher).onFirst().performClick()
        settle()
    }

    /** Another app's shared text waits for the person to pick a chat. */
    private fun offerShare() {
        val payload = SharePayload("shared text", emptyList(), "text/plain", importReady = true)
        val shell = activity.get().mainShellStateHolder
        val request = ShareRequest(payload, shortcutId = null, requestId = DICTATION_RETURN_SHARE)
        shell.acceptInboundShareRequest(request)
        assertTrue(shell.promoteInboundShareRequest(request, persisted = false))
    }

    /** How many composers are in the shell, whether a window lies over them or not. */
    private fun composerCount(): Int {
        val composers = composeRule.onAllNodesWithTag(COMPOSER_RESIZE_GESTURE_TAG)
        return composers.fetchSemanticsNodes().size
    }

    /** Whether a window of the app lies over the shell. */
    private fun windowOnTop(): Boolean = ShadowDialog.getShownDialogs().any { it.isShowing }

    /** Checks that no notice was used up so far. */
    fun assertNothingSaidYet() {
        repeat(DICTATION_RETURN_SETTLE_ROUNDS) { settle() }
        assertEquals("$label: notices too early", 0, mentions.size)
    }

    /** Sets a recording of the origin chat aside, as a dictation that failed behind another app does. */
    fun loseADictation() = app.conversationDictation.setAside(fixture.target.groupIdHex)

    /** Leaves unsaved words of the other chat in charge, after this person was removed from it. */
    fun loseTheOtherChat() =
        with(app.conversationDictation) {
            val target = dictationReturnTarget(groupOf(DictationReturnLanding.OtherChat))
            val reason = ConversationDictationFailure.Unknown
            val lost = DICTATION_RETURN_SESSION + 1
            state = ConversationDictationState.Failed(lost, target, reason, retainedTranscript = "words")
            draftTargetRemoved = true
        }

    /** Checks how often the recording was mentioned on the way to [landing] and that later returns stay quiet. */
    fun assertMentioned(landing: DictationReturnLanding) {
        awaitScreen(landing)
        assertMentioned(times = if (landing == DictationReturnLanding.OriginChat) 0 else 1)
        if (landing == DictationReturnLanding.OriginChat) {
            val cards = composeRule.onAllNodesWithTag(DICTATION_KEPT_RECORDING_TAG).fetchSemanticsNodes()
            assertEquals("$label shows the recording in its chat", 1, cards.size)
        }
    }

    /** Checks that the recording was mentioned [times], also after leaving and coming back once more. */
    fun assertMentioned(times: Int) {
        repeat(DICTATION_RETURN_SETTLE_ROUNDS) { settle() }
        assertEquals("$label: notices", times, mentions.size)
        leave()
        comeBack()
        if (app.appLock.screenVisible) composeRule.runOnIdle { app.appLock.markUnlockSucceeded() }
        repeat(DICTATION_RETURN_SETTLE_ROUNDS) { settle() }
        assertEquals("$label: notices after another return", times, mentions.size)
    }

    /** A trusted tap on a message notification of [chat] in [accountRef]. */
    fun tapOn(
        chat: DictationReturnLanding,
        accountRef: String = ConversationTimelineTestIds.ACCOUNT_REF,
    ): Intent {
        val target = NotificationTarget(accountRef, groupOf(chat), null, NotificationTargetKind.MESSAGE)
        val token =
            NotificationTapTokens.create(context as Context).tokenFor(DICTATION_RETURN_NOTIFICATION_KEY, accountRef)
        return Intent(context, MainActivity::class.java).also {
            NotificationNavigation.applyToIntent(it, target, DICTATION_RETURN_NOTIFICATION_KEY, token)
        }
    }

    /** Waits until App Lock covers the app, or until it has made up its mind and uncovered it. */
    fun awaitLock(covered: Boolean) =
        awaitCondition("App Lock never became covered=$covered") {
            app.appLock.screenVisible == covered && !app.appLock.evaluationPending
        }

    /** Waits for asynchronous shell settlement, idling the main looper between checks. */
    fun awaitCondition(
        reason: String,
        condition: () -> Boolean,
    ) {
        runCatching {
            composeRule.waitUntil(DICTATION_RETURN_WAIT_MILLIS) {
                shadowOf(Looper.getMainLooper()).idle()
                condition()
            }
        }.onFailure { throw AssertionError("$label: $reason", it) }
        composeRule.waitForIdle()
    }

    /** Ends the Activity, the lock and the recording of this case. */
    fun close() {
        observer.dispose()
        composeRule.runOnIdle { app.appLock.updateRequired(false) }
        if (::activity.isInitialized) activity.pause().stop().destroy()
        app.conversationDictation.parkedRecoveries.clear()
        app.conversationDictation.cancel()
    }

    /** Waits until [screen] is what the shell shows. */
    private fun awaitScreen(screen: DictationReturnLanding) {
        val chat = if (screen == DictationReturnLanding.ChatList) null else groupOf(screen)
        val shell = context.mainShellProcessState
        awaitCondition("never landed in $screen") {
            val selected = shell.selectedChat.value?.id
            selected == chat && (chat != null || rowShown())
        }
        settle()
    }

    /** The group that a landing stands for. */
    private fun groupOf(chat: DictationReturnLanding): String {
        val other = fixture.rows.first()
        return if (chat == DictationReturnLanding.OriginChat) fixture.target.groupIdHex else other.groupIdHex
    }

    /** True while the chat list shows its first row. */
    private fun rowShown(): Boolean {
        val rows = composeRule.onAllNodesWithTag("chat.row.${fixture.rows.first().groupIdHex}")
        return rows.fetchSemanticsNodes().isNotEmpty()
    }

    /** Lets route transitions and recompositions finish, and hands the focus to the window on top. */
    private fun settle(millis: Long = DICTATION_RETURN_SETTLE_MILLIS) {
        composeRule.mainClock.advanceTimeBy(millis)
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.waitForIdle()
        focusTopWindow()
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.waitForIdle()
    }

    /** Gives the shell the window focus unless another window has it, which Robolectric leaves to the test. */
    private fun focusTopWindow() {
        val focused = inFront && !windowOnTop()
        composeRule.runOnUiThread { activity.windowFocusChanged(focused) }
    }
}
