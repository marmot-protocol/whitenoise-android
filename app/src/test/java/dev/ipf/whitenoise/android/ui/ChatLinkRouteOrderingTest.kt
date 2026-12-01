package dev.ipf.whitenoise.android.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.ProfileIntentData
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.NotificationInboundState
import dev.ipf.whitenoise.android.restoredLaunchIntent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A chat link resolves in the order the user navigated (#4186). A lookup, in-app or from another app, that finishes
 * after a newer route or a newer link was accepted drops its result. A newer route also clears a pending account
 * chooser, and a chat link never swaps the shell for the root loading screen while it resolves.
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ChatLinkRouteOrderingTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A notification tap that arrives while an in-app chat link reads its holders wins the screen. */
    @Test
    fun notificationRouteDuringLookupDropsTheLinkResult() =
        runTest {
            val inbound = NotificationInboundState()
            val lookups = InAppChatLinkLookups(this) { inbound }
            val holdersRead = CompletableDeferred<ChatLinkOutcome>()
            val applied = mutableListOf<ChatLinkOutcome>()

            lookups.launch(resolve = { holdersRead.await() }, apply = applied::add)
            runCurrent()
            inbound.route(OPEN.target, null, null, null, null)
            holdersRead.complete(OPEN)
            runCurrent()

            assertTrue(applied.isEmpty())
        }

    /** A lookup that finishes while no newer route arrived applies its outcome once. */
    @Test
    fun currentLookupAppliesItsOutcome() =
        runTest {
            val inbound = NotificationInboundState()
            val lookups = InAppChatLinkLookups(this) { inbound }
            val applied = mutableListOf<ChatLinkOutcome>()

            lookups.launch(resolve = { OPEN }, apply = applied::add)
            runCurrent()

            assertEquals(listOf(OPEN), applied)
        }

    /** A second in-app link supersedes the first lookup, so only the newer link's outcome lands. */
    @Test
    fun newerInAppLinkSupersedesTheOlderLookup() =
        runTest {
            val inbound = NotificationInboundState()
            val lookups = InAppChatLinkLookups(this) { inbound }
            val firstRead = CompletableDeferred<ChatLinkOutcome>()
            val applied = mutableListOf<ChatLinkOutcome>()

            lookups.launch(resolve = { firstRead.await() }, apply = applied::add)
            runCurrent()
            lookups.launch(resolve = { NOTICE }, apply = applied::add)
            firstRead.complete(OPEN)
            runCurrent()

            assertEquals(listOf(NOTICE), applied)
        }

    /**
     * A profile opened from inside the app is a newer navigation: it cancels the pending in-app lookup and advances the
     * shared generation, so neither that lookup nor an older external one shows a chooser or notice after the profile.
     */
    @Test
    fun anOpenedProfileSupersedesPendingChatLinkLookups() =
        runTest {
            val inbound = NotificationInboundState()
            inbound.route(null, null, CHAT_LINK, null, null)
            val externalAcceptedAt = inbound.routeGeneration
            val lookups = InAppChatLinkLookups(this) { inbound }
            val tapRead = CompletableDeferred<ChatLinkOutcome>()
            val applied = mutableListOf<ChatLinkOutcome>()

            lookups.launch(resolve = { tapRead.await() }, apply = applied::add)
            runCurrent()
            lookups.supersede()
            tapRead.complete(OPEN)
            runCurrent()

            assertTrue(applied.isEmpty())
            assertNull(OPEN.ifStillCurrent(inbound, externalAcceptedAt))
        }

    /**
     * A link tapped inside the app while a link from another app is still being looked up wins: the tap advances the
     * shared generation when it is accepted, so the older external result is dropped even if it finishes first.
     */
    @Test
    fun newerInAppTapWinsOverAnOlderExternalLookup() =
        runTest {
            val inbound = NotificationInboundState()
            inbound.route(null, null, CHAT_LINK, null, null)
            val externalAcceptedAt = inbound.routeGeneration
            val lookups = InAppChatLinkLookups(this) { inbound }
            val tapRead = CompletableDeferred<ChatLinkOutcome>()
            val applied = mutableListOf<ChatLinkOutcome>()

            lookups.launch(resolve = { tapRead.await() }, apply = applied::add)
            runCurrent()
            assertNull(OPEN.ifStillCurrent(inbound, externalAcceptedAt))
            tapRead.complete(NOTICE)
            runCurrent()

            assertEquals(listOf(NOTICE), applied)
        }

    /** The route generation is saved with the Activity, so a chooser restored after process death still matches. */
    @Test
    fun routeGenerationSurvivesProcessDeath() {
        val saved = SavedStateHandle()
        NotificationInboundState(saved).route(null, null, CHAT_LINK, null, null)
        val restored = NotificationInboundState(saved)
        val choice = ChatLinkAccountChoice("group", listOf("a", "b")).offeredUnder(NotificationInboundState(saved))

        assertEquals(1L, restored.routeGeneration)
        assertEquals(restored.routeGeneration, choice.routeGeneration)
    }

    /**
     * A delivered link stays saved, through process death, until it settles or a newer route or in-app link supersedes
     * it. Settling another link leaves it pending, and a personal invitation is saved elsewhere. Only that saved link
     * is routed again by a recreated Activity (#4186).
     */
    @Test
    fun aLinkStaysPendingOnlyUntilItSettlesOrIsSuperseded() {
        val saved = SavedStateHandle()
        NotificationInboundState(saved).route(null, null, CHAT_LINK, null, null)
        assertEquals(CHAT_LINK, NotificationInboundState(saved).pendingLink)

        NotificationInboundState(saved).supersede()
        assertNull(NotificationInboundState(saved).pendingLink)

        val profile = NotificationInboundState(saved).apply { route(null, null, PROFILE_LINK, null, null) }
        profile.settleLink(CHAT_LINK)
        assertEquals("settling an older link keeps this one", PROFILE_LINK, NotificationInboundState(saved).pendingLink)
        profile.settleLink(PROFILE_LINK)
        assertNull(NotificationInboundState(saved).pendingLink)

        NotificationInboundState(saved).route(null, null, INVITE_LINK, null, null)
        assertNull("invitations are saved by the Activity", NotificationInboundState(saved).pendingLink)
    }

    /**
     * A recreated Activity routes only the saved pending link: not a stored link that settled or was superseded, and
     * not an older launch intent Android restores after process death. A handled profile link therefore cannot route
     * again and discard an account chooser restored since. Every link's intent is cleared, while a new delivery of the
     * same link still routes.
     */
    @Test
    fun aRestoredActivityRoutesOnlyTheSavedPendingLink() {
        val consumed = ProfileIntentData(CHAT_LINK, restoring = true, pendingLink = null)
        assertNull(consumed.payload)
        assertTrue(consumed.isOneShot(hasNotification = false, hasShare = false))
        val handledProfile = ProfileIntentData(PROFILE_LINK, restoring = true, pendingLink = null)
        assertNull(handledProfile.payload)
        assertTrue(handledProfile.isOneShot(hasNotification = false, hasShare = false))

        assertEquals(OTHER_CHAT_LINK, ProfileIntentData(CHAT_LINK, restoring = true, OTHER_CHAT_LINK).payload)
        assertEquals(OTHER_CHAT_LINK, ProfileIntentData(null, restoring = true, OTHER_CHAT_LINK).payload)
        assertEquals(CHAT_LINK, ProfileIntentData(CHAT_LINK, restoring = false, OTHER_CHAT_LINK).payload)
        assertEquals(PROFILE_LINK, ProfileIntentData(PROFILE_LINK, restoring = false).payload)
        assertFalse(ProfileIntentData(null, restoring = false).isOneShot(hasNotification = false, hasShare = false))
    }

    /**
     * After process death Android restores the task's original launch intent, here an older profile link. A saved
     * pending chat link replaces it, so the recreated Activity routes the newer link. A first launch, or a recreation
     * with nothing pending, keeps the intent it was given (#4186).
     */
    @Test
    fun aSavedPendingLinkReplacesAnOlderRestoredLaunchIntent() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val launch = Intent(Intent.ACTION_VIEW, Uri.parse(PROFILE_LINK), context, MainActivity::class.java)

        val restored = restoredLaunchIntent(context, launch, OTHER_CHAT_LINK, Bundle())

        assertEquals(OTHER_CHAT_LINK, restored?.dataString)
        assertEquals(Intent.ACTION_VIEW, restored?.action)
        assertSame(launch, restoredLaunchIntent(context, launch, OTHER_CHAT_LINK, savedState = null))
        assertSame(launch, restoredLaunchIntent(context, launch, pendingLink = null, Bundle()))
    }

    /** A newer inbound route closes the account chooser that was offered under an older one. */
    @Test
    fun newerRouteClearsThePendingChooser() {
        var routeGeneration by mutableLongStateOf(7L)
        var choice by mutableStateOf<ChatLinkAccountChoice?>(ChatLinkAccountChoice("group", listOf("a", "b"), 7L))
        composeRule.setContent {
            ChatLinkChoiceSupersededEffect(choice, routeGeneration) { choice = null }
        }
        composeRule.waitForIdle()
        assertEquals(listOf("a", "b"), choice?.accountRefs)

        routeGeneration += 1
        composeRule.waitForIdle()

        assertNull(choice)
    }

    /**
     * A chooser restored after recreation keeps the generation it was offered under, so a newer route accepted before
     * the root first composes still closes it, and selecting an account can no longer reopen the older link.
     */
    @Test
    fun restoredChooserClosesWhenANewerRouteArrivedBeforeTheFirstComposition() {
        val saved = ChatLinkAccountChoice("group", listOf("a", "b"), 7L)
        val restored = with(ChatLinkAccountChoiceSaver) { restore(SaverScope { true }.save(saved)!!) }
        assertEquals(saved, restored)
        var choice by mutableStateOf(restored)
        composeRule.setContent {
            ChatLinkChoiceSupersededEffect(choice, routeGeneration = 8L) { choice = null }
        }
        composeRule.waitForIdle()

        assertNull(choice)
    }

    /** Only a non-chat payload takes over the root with the loading screen while it resolves. */
    @Test
    fun onlyNonChatPayloadsShowTheRootLoadingScreen() {
        assertFalse("marmot://chat/0123456789abcdef0123456789abcdef".showsRootLoading())
        assertFalse("marmot://chat/not-hex".showsRootLoading())
        assertFalse((null as String?).showsRootLoading())
        assertTrue(PROFILE_LINK.showsRootLoading())
    }

    /**
     * Every routed intent advances the generation a lookup compares against, and so does a sign-in alert, profile
     * chooser or update tap that bypasses routing. A plain launcher intent routes nothing and leaves it alone. Only a
     * delivered link takes a new link request ID, so a newer route never restarts a link lookup.
     */
    @Test
    fun everyInboundRouteAdvancesTheGeneration() {
        val inbound = NotificationInboundState()

        inbound.route(null, null, null, null, null)
        assertEquals(0L, inbound.routeGeneration)
        inbound.route(null, null, PROFILE_LINK, null, null)
        inbound.route(OPEN.target, null, null, PROFILE_LINK, null)
        inbound.supersede()

        assertEquals(3L, inbound.routeGeneration)
        assertEquals(1L, inbound.linkRequestId)
    }

    private companion object {
        val OPEN = ChatLinkOutcome.Open(chatLinkTarget("account", "group"))
        val NOTICE = ChatLinkOutcome.Notice(R.string.chat_link_not_found)
        const val CHAT_LINK = "marmot://chat/0123456789abcdef0123456789abcdef"
        const val OTHER_CHAT_LINK = "marmot://chat/fedcba9876543210fedcba9876543210"
        const val PROFILE_LINK = "marmot://profile/npub1sg6plzptd64u62a878hep2kev88swjh3tw00gjsfl8f237lmu63q0uf63m"
        const val INVITER = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
        const val INVITE_LINK = "https://www.whitenoise.chat/invite#$INVITER"
    }
}
