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
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationMode
import dev.ipf.whitenoise.android.audio.ConversationDictationParkedAudio
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.audio.ParkedRecovery
import dev.ipf.whitenoise.android.audio.mentionUnseenRecovery
import dev.ipf.whitenoise.android.notifications.NotificationNavigation
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.NotificationTargetKind
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.share.ShareRequest
import dev.ipf.whitenoise.android.state.AppLockDelay
import dev.ipf.whitenoise.android.state.AppPhase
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import org.robolectric.shadows.ShadowDialog

/**
 * Registered gate for the notice about a dictation recording that waits in a chat.
 *
 * A recording can fail while nobody looks at the app. On the way back the notice names it once, unless the person
 * lands in the chat that shows it. The production Activity is driven through every way back, because the chat that
 * was open before says nothing about the chat a notification opens, and App Lock takes the shell off the screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi", application = ContractShellTestApplication::class)
class DictationReturnNoticeCoverageTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    /** Coming back from another app shows the screen that was left. */
    @Test
    fun aPlainReturnMentionsTheRecordingUnlessItsChatIsOpen() = everyLanding { it.comeBack() }

    /** The lock screen replaces the shell, so the chat is only back some frames after the unlock. */
    @Test
    fun clearingAppLockMentionsTheRecordingUnlessItsChatIsOpen() =
        everyLanding(lockDelay = AppLockDelay.Immediately) { visit ->
            visit.comeBack()
            visit.awaitLock(true)
            composeRule.runOnIdle { visit.app.appLock.markUnlockSucceeded() }
            visit.awaitLock(false)
        }

    /** Within its delay App Lock covers the app only until it has read the clock, without a prompt. */
    @Test
    fun anAppLockThatDecidesNotToLockMentionsTheRecordingUnlessItsChatIsOpen() =
        everyLanding(lockDelay = AppLockDelay.FiveMinutes) { visit ->
            visit.comeBack()
            visit.awaitLock(false)
        }

    /** A notification for a chat of this profile replaces whatever was open before. */
    @Test
    fun aNotificationTapMentionsTheRecordingUnlessItOpensItsChat() {
        for ((before, tapped) in listOf(
            Landing.OriginChat to Landing.OtherChat,
            Landing.OtherChat to Landing.OriginChat,
            Landing.ChatList to Landing.OriginChat,
            Landing.ChatList to Landing.OtherChat,
        )) {
            visit("$before, tap opens $tapped", before) { visit ->
                visit.comeBack(tap = visit.tapOn(tapped))
                visit.assertMentioned(landing = tapped)
            }
        }
    }

    /** The same group in another profile is another chat, which does not show the recording. */
    @Test
    fun aNotificationForAnotherProfileMentionsTheRecordingOnce() {
        visit("tap for another profile", Landing.OriginChat) { visit ->
            visit.comeBack(tap = visit.tapOn(Landing.OriginChat, OTHER_ACCOUNT.label))
            visit.awaitCondition("the profile never changed") { visit.app.activeAccountRef == OTHER_ACCOUNT.label }
            visit.assertMentioned(times = 1)
        }
    }

    /** Words of a chat that is gone wait in the shell. The recording of another chat can still be finished there. */
    @Test
    fun aRecordingIsNotCalledLostBecauseAnotherChatIsGone() {
        visit("the other chat is gone", Landing.ChatList) { visit ->
            visit.loseTheOtherChat()
            visit.comeBack()
            visit.assertMentioned(Landing.ChatList)
        }
    }

    /**
     * What covers the chat hides its Retry and Discard. Closing it shows them, so nothing has to be said over them, and
     * nothing about them anywhere else later.
     */
    @Test
    fun closingWhatCoversItsChatShowsTheRecordingWithoutANotice() {
        for (cover in Cover.entries) {
            visit("$cover closes", Landing.OriginChat, cover = cover) { visit ->
                visit.comeBack()
                visit.uncover(cover)
                visit.assertMentioned(Landing.OriginChat)
                visit.follow(visit.tapOn(Landing.OtherChat))
                visit.assertMentioned(times = 0)
            }
        }
    }

    /** Someone who goes on to another chat from there never saw the recording, so it is said there once. */
    @Test
    fun leavingWhatCoversItsChatForAnotherOneMentionsTheRecordingOnce() {
        for (cover in Cover.entries) {
            visit("$cover, then another chat", Landing.OriginChat, cover = cover) { visit ->
                visit.comeBack()
                visit.follow(visit.tapOn(Landing.OtherChat))
                visit.assertMentioned(Landing.OtherChat)
            }
        }
    }

    /** A notice lasts two seconds, so one that starts underneath a window would be over before that window closes. */
    @Test
    fun aNoticeWaitsForTheWindowThatCoversTheScreen() {
        for (landing in listOf(Landing.OtherChat, Landing.ChatList)) {
            visit("$landing underneath a profile", landing, cover = Cover.Profile) { visit ->
                visit.comeBack()
                visit.assertNothingSaidYet()
                visit.uncover(Cover.Profile)
                visit.assertMentioned(landing)
            }
        }
    }

    /** Its chat was open long before the dictation failed, but someone who only glances at it may miss the card. */
    @Test
    fun aGlanceAtItsChatKeepsTheNoticeForTheNextScreen() {
        visit("a glance", Landing.OriginChat) { visit ->
            repeat(2) {
                visit.comeBack(look = GLANCE_MILLIS)
                visit.leave()
            }
            visit.comeBack(look = GLANCE_MILLIS)
            visit.follow(visit.tapOn(Landing.OtherChat))
            visit.assertMentioned(Landing.OtherChat)
        }
    }

    /** Turning the phone keeps the Activity and a new font size replaces it, and neither is another way back. */
    @Test
    fun turningThePhoneNeitherRepeatsNorLosesTheNotice() {
        for (change in Change.entries) {
            visit("$change where the notice was shown", Landing.OtherChat) { visit ->
                visit.comeBack(look = GLANCE_MILLIS)
                visit.apply(change)
                visit.assertMentioned(Landing.OtherChat)
            }
            visit("$change over the recording", Landing.OriginChat) { visit ->
                visit.comeBack(look = GLANCE_MILLIS)
                visit.apply(change)
                visit.assertMentioned(Landing.OriginChat)
                visit.follow(visit.tapOn(Landing.OtherChat))
                visit.assertMentioned(times = 0)
            }
        }
    }

    /** Leaves the app from every screen, lets a dictation fail meanwhile and checks where [wayBack] ends. */
    private fun everyLanding(
        lockDelay: AppLockDelay? = null,
        wayBack: (Visit) -> Unit,
    ) {
        for (landing in Landing.entries) {
            visit("back in $landing", landing, lockDelay) { visit ->
                wayBack(visit)
                visit.assertMentioned(landing)
            }
        }
    }

    /** The screen someone sees after they came back. */
    private enum class Landing { OriginChat, OtherChat, ChatList }

    /**
     * What can cover a chat, one of every kind: a window over the shell that a link or another app opens, a page in
     * place of the whole shell, a page in place of the transcript and a bar in place of the composer.
     */
    private enum class Cover { Profile, SharePicker, NewGroup, Details, Search }

    /** What changes the window in front of someone. */
    private enum class Change { Rotation, NewActivity }

    /**
     * Opens the app on [before], with [cover] over it, leaves it and lets a dictation of [Landing.OriginChat] fail
     * before [exercise].
     */
    private fun visit(
        label: String,
        before: Landing,
        lockDelay: AppLockDelay? = null,
        cover: Cover? = null,
        exercise: (Visit) -> Unit,
    ) {
        val context = ApplicationProvider.getApplicationContext<WhiteNoiseApplication>()
        val fixture =
            ReturnFixture(
                additionalAccounts = listOf(OTHER_ACCOUNT),
                timelineScripts = List(OPENS) { ScriptedConversationTimelineSubscription(timelinePage(MESSAGE)) },
                distinctGroupsPerRow = true,
            )
        val seededBootstrap = CompletableDeferred<Unit>()
        seedStartup(fixture.appState, seededBootstrap)
        ContractShellTestApplication.fixtureAppState = fixture.appState
        try {
            withGlobalSnapshotApply {
                val visit = Visit(label, fixture, context)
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
    private inner class Visit(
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
            screen: Landing,
            lockDelay: AppLockDelay?,
        ) {
            val launch = if (screen == Landing.ChatList) Intent(context, MainActivity::class.java) else tapOn(screen)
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
            look: Long = SETTLE_MILLIS,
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
        fun apply(change: Change) {
            val before = activity.get()
            val turned = Configuration(before.resources.configuration)
            turned.orientation = Configuration.ORIENTATION_LANDSCAPE
            turned.screenWidthDp = before.resources.configuration.screenHeightDp
            turned.screenHeightDp = before.resources.configuration.screenWidthDp
            if (change == Change.Rotation) activity.configurationChange(turned) else activity.recreate()
            assertEquals("$label: the same Activity", change == Change.Rotation, before === activity.get())
            settle(GLANCE_MILLIS)
        }

        /** Opens what [tap] points at while the app is already in front. */
        fun follow(tap: Intent) {
            activity.newIntent(tap)
            settle()
        }

        /** Opens [cover] over the current screen the way the app does. */
        fun cover(cover: Cover) {
            when (cover) {
                Cover.Profile -> composeRule.runOnIdle { app.presentProfile(OTHER_ACCOUNT.label) }
                Cover.SharePicker -> composeRule.runOnIdle { offerShare() }
                Cover.NewGroup -> {
                    cover(Cover.Profile)
                    tap(hasTestTag("person_profile.groups_hub"))
                    tap(hasTestTag("person_profile.start_group"))
                }
                Cover.Details -> tap(opensChatInfo())
                Cover.Search -> {
                    composeRule.runOnIdle { app.updateHeaderShortcutsForDevice(listOf(HeaderShortcut.Search)) }
                    tap(hasTestTag(CONVERSATION_HEADER_SEARCH_TAG))
                }
            }
            settle()
            assertTrue("$label: $cover covers nothing", windowOnTop() || composerCount() == 0)
        }

        /** Closes [cover] again. */
        fun uncover(cover: Cover) {
            when (cover) {
                Cover.Profile -> composeRule.runOnIdle { app.clearPresentedProfile() }
                Cover.SharePicker ->
                    composeRule.runOnIdle { activity.get().mainShellStateHolder.clearPendingShareRequest(SHARE) }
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
            val request = ShareRequest(payload, shortcutId = null, requestId = SHARE)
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
            repeat(SETTLE_ROUNDS) { settle() }
            assertEquals("$label: notices too early", 0, mentions.size)
        }

        /** Sets a recording of the origin chat aside, as a dictation that failed behind another app does. */
        fun loseADictation() = app.conversationDictation.setAside(fixture.target.groupIdHex)

        /** Leaves unsaved words of the other chat in charge, after this person was removed from it. */
        fun loseTheOtherChat() =
            with(app.conversationDictation) {
                val target = dictationTarget(groupOf(Landing.OtherChat))
                val reason = ConversationDictationFailure.Unknown
                state = ConversationDictationState.Failed(SESSION + 1, target, reason, retainedTranscript = "words")
                draftTargetRemoved = true
            }

        /** Checks how often the recording was mentioned on the way to [landing] and that later returns stay quiet. */
        fun assertMentioned(landing: Landing) {
            awaitScreen(landing)
            assertMentioned(times = if (landing == Landing.OriginChat) 0 else 1)
            if (landing == Landing.OriginChat) {
                val cards = composeRule.onAllNodesWithTag(DICTATION_KEPT_RECORDING_TAG).fetchSemanticsNodes()
                assertEquals("$label shows the recording in its chat", 1, cards.size)
            }
        }

        /** Checks that the recording was mentioned [times], also after leaving and coming back once more. */
        fun assertMentioned(times: Int) {
            repeat(SETTLE_ROUNDS) { settle() }
            assertEquals("$label: notices", times, mentions.size)
            leave()
            comeBack()
            if (app.appLock.screenVisible) composeRule.runOnIdle { app.appLock.markUnlockSucceeded() }
            repeat(SETTLE_ROUNDS) { settle() }
            assertEquals("$label: notices after another return", times, mentions.size)
        }

        /** A trusted tap on a message notification of [chat] in [accountRef]. */
        fun tapOn(
            chat: Landing,
            accountRef: String = ConversationTimelineTestIds.ACCOUNT_REF,
        ): Intent {
            val target = NotificationTarget(accountRef, groupOf(chat), null, NotificationTargetKind.MESSAGE)
            val token = NotificationTapTokens.create(context as Context).tokenFor(NOTIFICATION_KEY, accountRef)
            return Intent(context, MainActivity::class.java).also {
                NotificationNavigation.applyToIntent(it, target, NOTIFICATION_KEY, token)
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
                composeRule.waitUntil(WAIT_MILLIS) {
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
        private fun awaitScreen(screen: Landing) {
            val chat = if (screen == Landing.ChatList) null else groupOf(screen)
            val shell = context.mainShellProcessState
            awaitCondition("never landed in $screen") {
                val selected = shell.selectedChat.value?.id
                selected == chat && (chat != null || rowShown())
            }
            settle()
        }

        /** The group that a landing stands for. */
        private fun groupOf(chat: Landing): String {
            val other = fixture.rows.first()
            return if (chat == Landing.OriginChat) fixture.target.groupIdHex else other.groupIdHex
        }

        /** True while the chat list shows its first row. */
        private fun rowShown(): Boolean {
            val rows = composeRule.onAllNodesWithTag("chat.row.${fixture.rows.first().groupIdHex}")
            return rows.fetchSemanticsNodes().isNotEmpty()
        }

        /** Lets route transitions and recompositions finish, and hands the focus to the window on top. */
        private fun settle(millis: Long = SETTLE_MILLIS) {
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

    /** Keeps a recording of [groupIdHex] that nobody has heard about yet. */
    private fun ConversationDictationController.setAside(groupIdHex: String) {
        val target = dictationTarget(groupIdHex)
        val failed = ConversationDictationState.Failed(SESSION, target, ConversationDictationFailure.NoMatch)
        val audio =
            object : ConversationDictationParkedAudio {
                /** Nothing is retried here. */
                override fun restore(): Boolean = false

                /** Nothing was recorded. */
                override fun discard() = Unit
            }
        parkedRecoveries += ParkedRecovery(failed, audio, completion.parkDraftRecovery(), 0L, recognition.snapshot())
        unseenRecoverySessions += SESSION
        mentionUnseenRecovery()
        assertTrue("nobody can read a notice behind another app", SESSION in unseenRecoverySessions)
    }

    /** A dictation into the empty draft of [groupIdHex]. */
    private fun dictationTarget(groupIdHex: String) =
        ConversationDictationTarget(
            accountRef = ConversationTimelineTestIds.ACCOUNT_REF,
            groupIdHex = groupIdHex,
            capturedDraft = TextFieldValue(""),
            capturedDraftRevision = 0L,
            mode = ConversationDictationMode.InApp,
        )

    /** Puts [appState] on its ready surface with a bootstrap in flight, so the Activity starts no native runtime. */
    private fun seedStartup(
        appState: WhiteNoiseAppState,
        attempt: CompletableDeferred<Unit>,
    ) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setPhase", AppPhase::class.java)
            .apply { isAccessible = true }
            .invoke(appState, AppPhase.Ready)
        runBlocking { appState.accountSession.bootstrapAttempts.currentOrStart { attempt } }
    }

    private companion object {
        const val SESSION = 7L
        const val OPENS = 8
        const val SETTLE_ROUNDS = 3
        const val SETTLE_MILLIS = 1_000L
        const val GLANCE_MILLIS = 300L
        const val WAIT_MILLIS = 10_000L
        const val SHARE = "dictation-return-share"
        const val NOTIFICATION_KEY = "dictation-return-notification"
        val OTHER_ACCOUNT = UiOtherFixtures.account("return-notice-other", "a1".repeat(32))
        val MESSAGE =
            timelineRecord("cd".repeat(32), 1uL)
                .copy(groupIdHex = ConversationTimelineTestIds.GROUP_ID, plaintext = "a message")
    }
}
