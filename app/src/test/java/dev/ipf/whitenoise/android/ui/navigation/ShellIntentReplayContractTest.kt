package dev.ipf.whitenoise.android.ui.navigation

import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.notifications.NotificationInboundState
import dev.ipf.whitenoise.android.notifications.NotificationNavigation
import dev.ipf.whitenoise.android.notifications.NotificationProfileTileRoute
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.NotificationTargetKind
import dev.ipf.whitenoise.android.notifications.PinnedConversationNavigation
import dev.ipf.whitenoise.android.notifications.PinnedShortcutTapState
import dev.ipf.whitenoise.android.state.AppLockController
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.updates.AppUpdateNavigation
import dev.ipf.whitenoise.android.updates.AppUpdateTapState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.android.controller.ComponentController
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Contract 7, third rule: a notification tap or an inbound share is a one-shot request. Once it has been handled,
 * recreating the production Activity must not route it a second time.
 *
 * After a real process death the platform hands the task's original launch intent back to a new Activity with the
 * saved state and no retained ViewModels (#4509). A Robolectric host cannot kill its process, so
 * [restoreAfterProcessDeath] models it: it saves the state, destroys the Activity and its ViewModels, releases the
 * process-owned shell state and creates a new Activity from that state and the original launch intent. App state
 * outlives it, so the tests compare route generations and presentation IDs across the boundary.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi", application = ContractShellTestApplication::class)
class ShellIntentReplayContractTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private val liveActivities = mutableListOf<ActivityController<MainActivity>>()

    @Test
    fun personalBrowserInviteSurvivesOnboardingRecreationAndIsConsumedOnce() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val url = "whitenoise://profile/$INVITER_NPUB?from=invite"
        val invite = Intent(Intent.ACTION_VIEW, Uri.parse(url), context, MainActivity::class.java)

        withLaunchedActivity(invite, initialPhase = AppPhase.Onboarding) { activity, fixture ->
            val app = fixture.appState
            assertNull(activity.get().intent.data)
            repeat(SETTLE_ROUNDS) { settle() }
            assertNull(app.pendingProfileNpub)

            relaunchWithCurrentIntent(activity)
            composeRule.runOnIdle { setPhase(app, AppPhase.Ready) }
            awaitCondition { app.pendingProfileNpub == INVITER_NPUB }
            val presentationId = app.pendingProfilePresentationId

            relaunchWithCurrentIntent(activity)
            repeat(SETTLE_ROUNDS) { settle() }
            assertEquals(
                "recreation must not queue the inviter again",
                presentationId,
                app.pendingProfilePresentationId,
            )
        }
    }

    /**
     * A handled profile link is one-shot: recreating the Activity does not present the profile again, so it cannot
     * advance the route generation and close an account chooser restored since (#4186).
     */
    @Test
    fun aHandledProfileLinkIsNotReplayedByActivityRecreation() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val uri = Uri.parse("whitenoise://profile/$INVITER_NPUB")
        val link = Intent(Intent.ACTION_VIEW, uri, context, MainActivity::class.java)

        withLaunchedActivity(link) { activity, fixture ->
            val app = fixture.appState
            awaitCondition { app.pendingProfileNpub == INVITER_NPUB }
            assertNull("the handled link's intent is cleared", activity.get().intent.data)
            val presentationId = app.pendingProfilePresentationId

            relaunchWithCurrentIntent(activity)
            repeat(SETTLE_ROUNDS) { settle() }

            assertEquals("recreation must not present it again", presentationId, app.pendingProfilePresentationId)
        }
    }

    /** A handled notification tap stays handled: after Back and an Activity recreation the chat list stays. */
    @Test
    fun aHandledNotificationTapIsNotReplayedByActivityRecreation() {
        withLaunchedActivity(notificationTapIntent()) { activity, fixture -> handledThenRecreated(activity, fixture) }
    }

    /**
     * An external chat link still resolving when a newer in-app link opens another chat stays consumed: recreating the
     * Activity neither looks the older link up again nor replaces the chat the in-app link opened, while a new
     * delivery of the same link still opens its chat (#4186).
     */
    @Test
    fun aSupersededExternalChatLinkIsNotReplayedByActivityRecreation() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val externalLink = Intent(Intent.ACTION_VIEW, Uri.parse(EXTERNAL_LINK), context, MainActivity::class.java)
        val externalLookupStarted = CountDownLatch(1)
        val releaseExternalLookup = CountDownLatch(1)
        val externalLookups = AtomicInteger()
        val holdFirstExternalLookup: (String) -> Unit = { groupIdHex ->
            if (groupIdHex == EXTERNAL_GROUP && externalLookups.getAndIncrement() == 0) {
                externalLookupStarted.countDown()
                releaseExternalLookup.await(WAIT_MILLIS, TimeUnit.MILLISECONDS)
            }
        }
        val linkMessage =
            CONVERSATION_MESSAGE.copy(
                plaintext = IN_APP_LINK,
                contentTokens = chatLinkDocument(IN_APP_LINK),
            )
        try {
            withLaunchedActivity(notificationTapIntent(), message = linkMessage, onChatRow = holdFirstExternalLookup) {
                activity,
                _,
                ->
                val process = (activity.get().application as WhiteNoiseApplication).mainShellProcessState
                awaitCondition { process.selectedChat.value?.id == ConversationTimelineTestIds.GROUP_ID }
                awaitCondition { inAppLinkShown() }

                activity.newIntent(externalLink)
                awaitCondition { externalLookupStarted.count == 0L }
                composeRule.onAllNodes(inAppLink, useUnmergedTree = true).onFirst().performClick()
                awaitCondition { process.selectedChat.value?.id == IN_APP_GROUP }

                relaunchWithCurrentIntent(activity)
                repeat(SETTLE_ROUNDS) { settle() }

                assertEquals("the in-app link's chat stays open", IN_APP_GROUP, process.selectedChat.value?.id)
                assertEquals("recreation must not look the older link up again", 1, externalLookups.get())

                // A new delivery of the same link is not a replay, so it still opens its chat.
                activity.newIntent(Intent(externalLink))
                awaitCondition { process.selectedChat.value?.id == EXTERNAL_GROUP }
            }
        } finally {
            releaseExternalLookup.countDown()
        }
    }

    /**
     * A share the shell has acknowledged stays handled: the recreated Activity does not parse the share intent
     * again, so no request is pending. The Robolectric host cannot persist a share's payload, so the shell never
     * routes it here, and the test acknowledges it through the Activity's own lifecycle seam instead.
     */
    @Test
    fun anAcknowledgedShareIsNotReplayedByActivityRecreation() {
        val share =
            Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java)
                .setAction(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, SHARED_TEXT)
        withLaunchedActivity(share) { activity, fixture ->
            val request = requireNotNull(activity.get().pendingInboundShareRequestForTest) { "no share was parsed" }
            assertEquals(SHARED_TEXT, request.payload.text)
            activity.get().acknowledgeInboundShareForTest(request.requestId)
            assertNull(activity.get().pendingInboundShareRequestForTest)

            relaunchWithCurrentIntent(activity)
            awaitCondition { rowShown(fixture) }
            repeat(SETTLE_ROUNDS) { settle() }

            assertTrue("the recreated Activity shows the chat list", rowShown(fixture))
            assertNull("no share may be pending again", activity.get().pendingInboundShareRequestForTest)
        }
    }

    /**
     * A share that launched the task and whose encrypted restore token was not saved yet, here because the host cannot
     * persist its payload, is restored from the launch intent after process death. Once acknowledged, a later process
     * death does not parse it again (#4509).
     */
    @Test
    fun aLaunchShareWithoutASavedRestoreTokenIsRestoredOnceAfterProcessDeath() {
        val share =
            Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java)
                .setAction(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, SHARED_TEXT)
        withLaunchedActivity(share) { activity, _ ->
            assertNotNull("the launch share is parsed", activity.get().pendingInboundShareRequestForTest)

            val restored = restoreAfterProcessDeath(activity, share)
            repeat(SETTLE_ROUNDS) { settle() }
            val request = requireNotNull(restored.get().pendingInboundShareRequestForTest) { "the share was lost" }
            assertEquals(SHARED_TEXT, request.payload.text)
            restored.get().acknowledgeInboundShareForTest(request.requestId)

            val again = restoreAfterProcessDeath(restored, share)
            repeat(SETTLE_ROUNDS) { settle() }
            assertNull("the acknowledged share is not parsed again", again.get().pendingInboundShareRequestForTest)
        }
    }

    /**
     * A notification tap that launched the task and was handled long ago is not routed again after process death,
     * although Android hands its intent back to the restored Activity (#4509).
     */
    @Test
    fun aHandledLaunchNotificationTapIsNotRoutedAgainAfterProcessDeath() {
        val launch = notificationTapIntent()
        withLaunchedActivity(launch) { activity, fixture ->
            val process = (activity.get().application as WhiteNoiseApplication).mainShellProcessState
            awaitCondition { process.selectedChat.value?.id == fixture.target.groupIdHex }
            Espresso.pressBack()
            awaitCondition { process.selectedChat.value == null && rowShown(fixture) }
            val generation = inboundState(activity).routeGeneration

            val restored = restoreAfterProcessDeath(activity, launch)
            awaitCondition { rowShown(fixture) }
            repeat(SETTLE_ROUNDS) { settle() }

            assertEquals("the restored tap is not a new route", generation, inboundState(restored).routeGeneration)
            assertNull("the handled tap must not select its chat again", process.selectedChat.value)
            assertFalse("the handled tap must not reopen its conversation", messageShown())
        }
    }

    /** A profile link that launched the task and was handled is not presented again after process death (#4509). */
    @Test
    fun aHandledLaunchProfileLinkIsNotRoutedAgainAfterProcessDeath() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val uri = Uri.parse("whitenoise://profile/$INVITER_NPUB")
        val launch = Intent(Intent.ACTION_VIEW, uri, context, MainActivity::class.java)

        withLaunchedActivity(launch) { activity, fixture ->
            val app = fixture.appState
            awaitCondition { app.pendingProfileNpub == INVITER_NPUB }
            val presentationId = app.pendingProfilePresentationId
            val generation = inboundState(activity).routeGeneration

            val restored = restoreAfterProcessDeath(activity, launch)
            repeat(SETTLE_ROUNDS) { settle() }

            assertEquals("the profile must not be presented again", presentationId, app.pendingProfilePresentationId)
            assertEquals("the restored link is not a new route", generation, inboundState(restored).routeGeneration)
        }
    }

    /**
     * A launch notification tap that still waits when the process dies, here for startup to finish, is restored once:
     * the restored Activity routes it and it opens its chat. Once handled, a later process death does not route it
     * again (#4509).
     */
    @Test
    fun aLaunchNotificationTapStillPendingAtProcessDeathIsRestoredOnce() {
        val launch = notificationTapIntent()
        withLaunchedActivity(launch, initialPhase = AppPhase.Bootstrapping) { activity, fixture ->
            val app = fixture.appState
            val process = (activity.get().application as WhiteNoiseApplication).mainShellProcessState
            repeat(SETTLE_ROUNDS) { settle() }
            assertNull("the tap waits for startup", process.selectedChat.value)

            val restored = restoreAfterProcessDeath(activity, launch)
            composeRule.runOnIdle { setPhase(app, AppPhase.Ready) }
            awaitCondition { process.selectedChat.value?.id == fixture.target.groupIdHex }
            Espresso.pressBack()
            awaitCondition { process.selectedChat.value == null && rowShown(fixture) }
            val generation = inboundState(restored).routeGeneration

            val again = restoreAfterProcessDeath(restored, launch)
            awaitCondition { rowShown(fixture) }
            repeat(SETTLE_ROUNDS) { settle() }

            assertEquals("the handled tap is not routed again", generation, inboundState(again).routeGeneration)
            assertNull("the handled tap must not select its chat again", process.selectedChat.value)
        }
    }

    /**
     * Issue #4509, case 1: a chat link offered the account chooser and settled, then the process died with the chooser
     * showing. The restored launch intent, an older notification tap, is not routed, so it cannot advance the route
     * generation and close the restored chooser, nor open its own chat.
     */
    @Test
    fun anAccountChooserShowingAtProcessDeathOutlivesTheRestoredLaunchIntent() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val launch = notificationTapIntent()
        val externalLink = Intent(Intent.ACTION_VIEW, Uri.parse(EXTERNAL_LINK), context, MainActivity::class.java)
        withLaunchedActivity(
            launch,
            additionalAccounts = OTHER_ACCOUNTS,
            holdsChat = { account, group ->
                group != EXTERNAL_GROUP || account != ConversationTimelineTestIds.ACCOUNT_REF
            },
        ) { activity, fixture ->
            val process = (activity.get().application as WhiteNoiseApplication).mainShellProcessState
            awaitCondition { process.selectedChat.value?.id == fixture.target.groupIdHex }
            Espresso.pressBack()
            awaitCondition { process.selectedChat.value == null && rowShown(fixture) }

            activity.newIntent(externalLink)
            awaitCondition { chooserShown() }
            val generation = inboundState(activity).routeGeneration
            assertNull("the link settled when it offered the chooser", inboundState(activity).pendingLink)

            val restored = restoreAfterProcessDeath(activity, launch)
            repeat(SETTLE_ROUNDS) { settle() }

            assertEquals("the launch tap is not routed again", generation, inboundState(restored).routeGeneration)
            assertTrue("the chooser is restored", chooserShown())
            assertNull("the launch tap must not open its chat", process.selectedChat.value)
        }
    }

    /**
     * Issue #4509, case 2: a pinned shortcut tap held while the App Lock decision loads is the newest route. An older
     * chat link still resolving is retired, so recreating the Activity neither routes that link again nor lets it
     * discard the held tap.
     */
    @Test
    fun aPinTapHeldForTheLockDecisionOutranksAnOlderPendingLinkOnRecreation() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val externalLink = Intent(Intent.ACTION_VIEW, Uri.parse(EXTERNAL_LINK), context, MainActivity::class.java)
        val pinTap = Intent(context, MainActivity::class.java).setAction(PinnedConversationNavigation.ACTION_OPEN)
        val externalLookupStarted = CountDownLatch(1)
        val releaseExternalLookup = CountDownLatch(1)
        val externalLookups = AtomicInteger()
        val holdFirstExternalLookup: (String) -> Unit = { groupIdHex ->
            if (groupIdHex == EXTERNAL_GROUP && externalLookups.getAndIncrement() == 0) {
                externalLookupStarted.countDown()
                releaseExternalLookup.await(WAIT_MILLIS, TimeUnit.MILLISECONDS)
            }
        }
        try {
            withLaunchedActivity(notificationTapIntent(), onChatRow = holdFirstExternalLookup) { activity, fixture ->
                val process = (activity.get().application as WhiteNoiseApplication).mainShellProcessState
                awaitCondition { process.selectedChat.value?.id == ConversationTimelineTestIds.GROUP_ID }
                activity.newIntent(externalLink)
                awaitCondition { externalLookupStarted.count == 0L }
                assertEquals(EXTERNAL_LINK, inboundState(activity).pendingLink)

                composeRule.runOnIdle { setAppLockEvaluationPending(fixture.appState, true) }
                activity.newIntent(pinTap)
                assertNotNull("the tap waits for the lock decision", pinTapState(activity).held)
                assertNull("the held tap retires the older link", inboundState(activity).pendingLink)

                relaunchWithCurrentIntent(activity)
                repeat(SETTLE_ROUNDS) { settle() }

                assertNotNull("recreation must keep the held tap", pinTapState(activity).held)
                assertEquals("recreation must not look the older link up again", 1, externalLookups.get())
            }
        } finally {
            releaseExternalLookup.countDown()
        }
    }

    /**
     * The Activity clears a tile intent once it queues the chooser, so a recreation while the lock decision is still
     * pending must keep the queued chooser in retained state, or the tap is lost and the launch replay record with it.
     */
    @Test
    fun aProfileTileTapWaitingForTheLockDecisionSurvivesRecreation() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val tileTap = NotificationProfileTileRoute.launchIntent(context)
        withLaunchedActivity(notificationTapIntent()) { activity, fixture ->
            composeRule.runOnIdle { setAppLockEvaluationPending(fixture.appState, true) }
            activity.newIntent(tileTap)
            assertTrue("the tile tap waits for the lock decision", tileRoute(activity).pending)

            relaunchWithCurrentIntent(activity)
            repeat(SETTLE_ROUNDS) { settle() }

            assertTrue("recreation must keep the tile tap", tileRoute(activity).pending)
        }
    }

    /**
     * MainActivity is exported, so any app can name the tile and update actions. Without the token this app minted
     * they must neither open their sheet nor retire the pending route; the app's own stamped intents still do.
     */
    @Test
    fun internalActionsWithoutTheAppMintedTokenAreDropped() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val forgedTile = Intent(context, MainActivity::class.java).setAction(NotificationProfileTileRoute.ACTION_OPEN)
        val forgedUpdate =
            Intent(AppUpdateNavigation.ACTION_OPEN_UPDATE, Uri.parse("darkmatter-update://available/2026.6.20"))
                .setClass(context, MainActivity::class.java)
        val wrongToken = Intent(forgedTile).putExtra("dev.ipf.whitenoise.android.extra.INTERNAL_TAP_TOKEN", "guess")
        withLaunchedActivity(notificationTapIntent()) { activity, fixture ->
            composeRule.runOnIdle { setAppLockEvaluationPending(fixture.appState, true) }
            val generation = inboundState(activity).routeGeneration

            listOf(forgedTile, forgedUpdate, wrongToken).forEach { activity.newIntent(it) }
            repeat(SETTLE_ROUNDS) { settle() }

            val afterForged = inboundState(activity).routeGeneration
            assertEquals("a forged action must not retire the pending route", generation, afterForged)
            assertFalse("a forged tile action must not queue the chooser", tileRoute(activity).pending)
            assertEquals("a forged update action must not queue the sheet", 0, activity.updateTaps().pending)

            // Under any other action the update URI is an ordinary unsupported link and never opens the sheet.
            activity.newIntent(Intent(forgedUpdate).setAction(Intent.ACTION_VIEW))
            repeat(SETTLE_ROUNDS) { settle() }
            assertEquals("an update URI under another action never queues the sheet", 0, activity.updateTaps().pending)
            val beforeMinted = inboundState(activity).routeGeneration

            activity.newIntent(NotificationProfileTileRoute.launchIntent(context))
            val updateTap = Intent(context, MainActivity::class.java)
            AppUpdateNavigation.applyToIntent(updateTap, "2026.6.20", NotificationTapTokens.create(context))
            activity.newIntent(updateTap)

            assertTrue("the tile's own launch still queues the chooser", tileRoute(activity).pending)
            assertEquals("the update notification's own tap still queues the sheet", 1, activity.updateTaps().pending)
            val afterMinted = inboundState(activity).routeGeneration
            assertEquals("the app's own taps are the newest routes", beforeMinted + 2, afterMinted)
        }
    }

    /**
     * The launch intent opens the target chat, Back returns to the list, and the recreated Activity keeps showing
     * the list with no chat selected.
     */
    private fun handledThenRecreated(
        activity: ActivityController<MainActivity>,
        fixture: ReturnFixture,
    ) {
        val first = activity.get()
        val process = (first.application as WhiteNoiseApplication).mainShellProcessState
        awaitCondition { process.selectedChat.value?.id == fixture.target.groupIdHex }
        awaitCondition { messageShown() }

        Espresso.pressBack()
        awaitCondition { process.selectedChat.value == null && rowShown(fixture) }
        assertFalse("Back must leave the conversation", messageShown())

        relaunchWithCurrentIntent(activity)
        val second = activity.get()
        assertTrue("recreation must build a new Activity", first !== second)
        awaitCondition { rowShown(fixture) }
        repeat(SETTLE_ROUNDS) { settle() }

        assertTrue("the recreated Activity shows the chat list", rowShown(fixture))
        assertNull("the handled request must not select its chat again", process.selectedChat.value)
        assertFalse("the handled request must not reopen its conversation", messageShown())
    }

    /**
     * Launches the production Activity with [intent] over a fixture whose conversation shows one message, and
     * always releases the seeded bootstrap and the fixture state.
     */
    private fun withLaunchedActivity(
        intent: Intent,
        initialPhase: AppPhase = AppPhase.Ready,
        message: TimelineMessageRecordFfi = CONVERSATION_MESSAGE,
        onChatRow: (groupIdHex: String) -> Unit = {},
        additionalAccounts: List<AccountSummaryFfi> = emptyList(),
        holdsChat: (accountRef: String, groupIdHex: String) -> Boolean = { _, _ -> true },
        exercise: (ActivityController<MainActivity>, ReturnFixture) -> Unit,
    ) {
        val scripts = List(OPEN_SCRIPTS) { ScriptedConversationTimelineSubscription(timelinePage(message)) }
        val fixture =
            ReturnFixture(
                additionalAccounts = additionalAccounts,
                timelineScripts = scripts,
                beforeChatListRow = onChatRow,
                holdsChat = holdsChat,
            )
        val seededBootstrap = CompletableDeferred<Unit>()
        seedStartup(fixture.appState, seededBootstrap, initialPhase)
        ContractShellTestApplication.fixtureAppState = fixture.appState
        try {
            withGlobalSnapshotApply {
                val activity = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
                liveActivities += activity
                try {
                    exercise(activity, fixture)
                } finally {
                    liveActivities.filterNot { it.get().isDestroyed }.forEach { it.pause().stop().destroy() }
                    liveActivities.clear()
                }
            }
        } finally {
            seededBootstrap.complete(Unit)
            // The last Activity is gone, so the process-owned shell state ends with it, as the task's removal does.
            ApplicationProvider.getApplicationContext<WhiteNoiseApplication>().mainShellProcessState.release()
            ContractShellTestApplication.fixtureAppState = null
        }
    }

    /**
     * Recreates the Activity the way the platform relaunches it for a configuration change: the new instance gets
     * the intent the old one last held (`ActivityThread.handleRelaunchActivityInner` passes `activity.mIntent` on),
     * not the original launch intent, which Robolectric's controller would otherwise reuse.
     */
    private fun relaunchWithCurrentIntent(activity: ActivityController<MainActivity>) {
        val current = activity.get().intent
        ComponentController::class.java
            .getDeclaredField("intent")
            .apply { isAccessible = true }
            .set(activity, current)
        activity.recreate()
    }

    /**
     * Models process death: saves the Activity's state, destroys it with its ViewModels, ends the process-owned shell
     * state as the last Activity's removal does, and creates a new Activity from the parcelled state and the task's
     * original [launch] intent, which Android hands back in place of the intent the Activity last held.
     */
    private fun restoreAfterProcessDeath(
        activity: ActivityController<MainActivity>,
        launch: Intent,
    ): ActivityController<MainActivity> = restoreShellAfterProcessDeath(activity, launch).also { liveActivities += it }

    private fun inboundState(activity: ActivityController<MainActivity>): NotificationInboundState =
        ViewModelProvider(activity.get())[NotificationInboundState::class.java]

    private fun pinTapState(activity: ActivityController<MainActivity>): PinnedShortcutTapState =
        ViewModelProvider(activity.get())[PinnedShortcutTapState::class.java]

    private fun tileRoute(activity: ActivityController<MainActivity>): NotificationProfileTileRoute =
        ViewModelProvider(activity.get())[NotificationProfileTileRoute::class.java]

    private fun ActivityController<MainActivity>.updateTaps() = ViewModelProvider(get())[AppUpdateTapState::class.java]

    /** True while the chat link's account chooser is composed. */
    private fun chooserShown(): Boolean {
        val title =
            ApplicationProvider
                .getApplicationContext<android.content.Context>()
                .getString(R.string.chat_link_choose_account_title)
        return composeRule.onAllNodes(hasText(title)).fetchSemanticsNodes().isNotEmpty()
    }

    /** Holds the App Lock decision as if its unlock timestamp were still loading. */
    private fun setAppLockEvaluationPending(
        appState: WhiteNoiseAppState,
        pending: Boolean,
    ) {
        AppLockController::class.java
            .getDeclaredMethod("setEvaluationPending", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(appState.appLock, pending)
    }

    /** A trusted tap on the fixture chat's message notification, signed with a live tap token. */
    private fun notificationTapIntent(): Intent {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val target =
            NotificationTarget(
                accountRef = ConversationTimelineTestIds.ACCOUNT_REF,
                groupIdHex = ConversationTimelineTestIds.GROUP_ID,
                messageIdHex = null,
                kind = NotificationTargetKind.MESSAGE,
            )
        val token = NotificationTapTokens.create(context).tokenFor(NOTIFICATION_KEY)
        return Intent(context, MainActivity::class.java).also {
            NotificationNavigation.applyToIntent(it, target, NOTIFICATION_KEY, token)
        }
    }

    /**
     * Puts [appState] on the requested surface with a bootstrap attempt already in flight, so the Activity's own
     * bootstrap call attaches to that attempt and never starts a native runtime.
     */
    private fun seedStartup(
        appState: WhiteNoiseAppState,
        attempt: CompletableDeferred<Unit>,
        phase: AppPhase,
    ) {
        setPhase(appState, phase)
        runBlocking { appState.accountSession.bootstrapAttempts.currentOrStart { attempt } }
    }

    private fun setPhase(
        appState: WhiteNoiseAppState,
        phase: AppPhase,
    ) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setPhase", AppPhase::class.java)
            .apply { isAccessible = true }
            .invoke(appState, phase)
    }

    /** True while the target chat's list row is composed. */
    private fun rowShown(fixture: ReturnFixture): Boolean {
        val rows = composeRule.onAllNodesWithTag("chat.row.${fixture.target.groupIdHex}")
        return rows.fetchSemanticsNodes().isNotEmpty()
    }

    /** True while the conversation's one message is composed. */
    private fun messageShown(): Boolean {
        val carriers = composeRule.onAllNodes(hasText(MESSAGE_TEXT, substring = true))
        return carriers.fetchSemanticsNodes().isNotEmpty()
    }

    /** True while the message's chat link to [IN_APP_GROUP] is composed. */
    private fun inAppLinkShown(): Boolean {
        val links = composeRule.onAllNodes(inAppLink, useUnmergedTree = true)
        return links.fetchSemanticsNodes().isNotEmpty()
    }

    /**
     * The message's chat link, named by its chat's title once the chat list has it, else by its URL. It is matched in
     * the unmerged tree, where the paragraph's own text node is exactly the link, so a tap at its center lands on the
     * link rather than elsewhere in the bubble. The chat list stays composed behind the open conversation and shows
     * the same title, so its rows are excluded.
     */
    private val inAppLink =
        (hasText(IN_APP_TITLE) or hasText(IN_APP_LINK)) and
            SemanticsMatcher("outside chat-list rows") { node ->
                generateSequence(node) { it.parent }.none {
                    it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("chat.row.") == true
                }
            }

    /** A one-paragraph message whose only content is the chat link [url]. */
    private fun chatLinkDocument(url: String) =
        MarkdownDocumentFfi(
            truncated = false,
            blocks =
                listOf(
                    MarkdownBlockFfi.Paragraph(
                        listOf(
                            MarkdownInlineFfi.Autolink(
                                url,
                                MarkdownAutolinkKindFfi.URI,
                                MarkdownLinkDestinationKindFfi.WEB,
                            ),
                        ),
                    ),
                ),
            blankLinesBefore = ByteArray(0),
        )

    /** Lets route transitions and a deferred open's bound pass. */
    private fun settle() {
        composeRule.mainClock.advanceTimeBy(SETTLE_MILLIS)
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.waitForIdle()
    }

    /** Waits for asynchronous shell settlement, idling the Robolectric main looper between checks. */
    private fun awaitCondition(condition: () -> Boolean) {
        composeRule.waitUntil(WAIT_MILLIS) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
        composeRule.waitForIdle()
    }

    private companion object {
        const val MESSAGE_TEXT = "replay contract only message"
        val CONVERSATION_MESSAGE =
            timelineRecord("cd".repeat(32), 1uL)
                .copy(groupIdHex = ConversationTimelineTestIds.GROUP_ID, plaintext = MESSAGE_TEXT)

        // The fixture's first two chat-list rows: the in-app link opens the first, the external link the second.
        val IN_APP_GROUP = "0a".repeat(16)
        val EXTERNAL_GROUP = "0b".repeat(16)
        const val IN_APP_TITLE = "Return chat 0"
        val IN_APP_LINK = "marmot://chat/$IN_APP_GROUP"
        val EXTERNAL_LINK = "marmot://chat/$EXTERNAL_GROUP"
        const val INVITER_NPUB = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"

        // Two more signed-in accounts that, unlike the active one, hold the external link's chat.
        val OTHER_ACCOUNTS =
            listOf("replay-other-a" to "a1", "replay-other-b" to "b1").map { (label, id) ->
                AccountSummaryFfi(
                    label = label,
                    accountIdHex = id.repeat(32),
                    localSigning = true,
                    externalSigning = false,
                    signedOut = false,
                    running = true,
                    unlinked = false,
                )
            }
        const val SHARED_TEXT = "shared once"
        const val NOTIFICATION_KEY = "replay-contract-notification"
        const val OPEN_SCRIPTS = 5
        const val SETTLE_ROUNDS = 3
        const val SETTLE_MILLIS = 1_000L
        const val WAIT_MILLIS = 10_000L
    }
}
