package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.Intent
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.AccountResidueMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Invariant: every notification tap route checks that its token was issued for the account it opens. A signed tap
 * proves account, chat, message and kind; an unsigned one (conversation shortcut, widget, card fallback, or a shortcut
 * pinned before this rule) opens its chat only when the stored owner of the token is the account the intent names, and
 * otherwise falls back to a plain launch. A widget tap judges the saved choice the running app sees, even when cold.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NotificationTapBindingCoverageTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private val issued = NotificationTarget("account-a", "group-a", null, NotificationTargetKind.MESSAGE)

    @Test
    fun unsignedTapOpensTheChatOnlyForTheAccountThatIssuedTheToken() {
        val tokens = NotificationTapTokens.create(context)
        val intent = unsignedIntent(issued, "shortcut-key", tokens.tokenFor("shortcut-key", "account-a"))
        assertEquals(issued, parse(intent, tokens))

        val token = tokens.tokenFor("shortcut-key", "account-a")
        val foreign = unsignedIntent(issued.copy(accountRef = "account-b"), "shortcut-key", token)
        assertNull(parse(foreign, tokens))

        tokens.removeAccounts(AccountResidueMatch.departing("account-a", accountId = null))
        assertNull(parse(intent, tokens))
    }

    @Test
    fun theLegacyBranchReceivesTheParsedTargetAndMainActivityBindsIt() {
        val parse = source("notifications/NotificationTarget.kt").functionBody("parse")
        assertTrue("isTrustedNotificationTap(notificationKey, token, target, isTrustedTapToken)" in parse)

        val activity = source("MainActivityNotificationTarget.kt")
        assertTrue("isTrustedTapToken = tokens::isValidForTarget" in activity)
        assertFalse("tokens.isValid(" in activity)

        val tokens = source("notifications/NotificationTapTokens.kt")
        assertTrue("attachmentIdentityDigest(target.accountRef)" in tokens.functionBody("isValidForTarget"))
    }

    /** A widget tap reads its saved choice only once the app runs, then binds its token to the account it opens. */
    @Test
    fun aWidgetTapJudgesTheRunningAppsChoiceAndBindsItsToken() {
        val tap = source("widget/ConversationWidgetTapTarget.kt").functionBody("widgetTapIntent")
        val running = tap.indexOf("runningState()")
        val choice = tap.indexOf("tapRequest(context, row)")
        val handOff = tap.indexOf("NotificationNavigation.applyToIntent(")
        assertTrue("the saved choice is read after the app state is obtained", running in 0 until choice)
        assertTrue("the chat is handed off only after the choice is read", choice in 0 until handOff)
        assertTrue("the token is bound to the opened account", "tokenFor(key, request.account)" in tap)

        val activity = source("widget/ConversationWidgetTapActivity.kt")
        assertTrue("every tap goes through the shared check", "widgetTapIntent(" in activity)
        val started = activity.functionBody("started")
        assertFalse("an app state that exists may still be starting", "initializedAppState()" in started)
        val startingWait = "if (state.phase == AppPhase.Bootstrapping) withTimeoutOrNull(WIDGET_READ_TIMEOUT_MS) {"
        assertTrue("a tap made while the app starts waits for that start", startingWait in started)
        assertTrue("the wait joins the app's own bootstrap", "state.bootstrap()" in started)
    }

    private fun source(path: String) = appModuleSource("src/main/java/dev/ipf/whitenoise/android/$path")

    private fun unsignedIntent(
        target: NotificationTarget,
        key: String,
        token: String,
    ): Intent = Intent().also { NotificationNavigation.applyToIntent(it, target, key, token) }

    private fun parse(
        intent: Intent,
        tokens: NotificationTapTokens,
    ) = NotificationNavigation.parse(intent, isTrustedTapToken = tokens::isValidForTarget)
}
