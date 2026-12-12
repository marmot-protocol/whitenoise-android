package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.inboundProfileDataString
import dev.ipf.whitenoise.android.state.AccountResidueMatch
import dev.ipf.whitenoise.android.state.PinnedShortcutLockDecision
import dev.ipf.whitenoise.android.updates.AppUpdateNavigation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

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

    /** Internal MainActivity actions require valid NotificationTapTokens; bare/malformed pins are ignored (#5135). */
    @Test
    fun internalNavigationActionsRequireAuthenticationAndSuppressLinkFallback() {
        val tokens = NotificationTapTokens.create(context)
        val tileRoute = NotificationProfileTileRoute()

        val forgedTile = Intent(NotificationProfileTileRoute.ACTION_OPEN, Uri.parse("whitenoise:profile"))
        assertFalse(tileRoute.accept(forgedTile, tokens))
        assertFalse(tileRoute.pending)
        assertNull(inboundProfileDataString(forgedTile, retainNotification = false))
        assertTrue(tileRoute.accept(NotificationProfileTileRoute.intent(context), tokens))
        assertTrue(tileRoute.pending)

        val forgedUpdate =
            Intent(AppUpdateNavigation.ACTION_OPEN_UPDATE, Uri.parse("darkmatter-update://available/2026.9.1"))
        assertFalse(AppUpdateNavigation.isUpdateTap(forgedUpdate, tokens))
        assertNull(inboundProfileDataString(forgedUpdate, retainNotification = false))
        val mintedUpdate = Intent()
        AppUpdateNavigation.applyToIntent(
            mintedUpdate,
            "2026.9.1",
            AppUpdateNavigation.issueToken(context, "2026.9.1"),
        )
        assertTrue(AppUpdateNavigation.isUpdateTap(mintedUpdate, tokens))

        val barePin = Intent(PinnedConversationNavigation.ACTION_OPEN)
        val badPin = Intent(PinnedConversationNavigation.ACTION_OPEN, Uri.parse("whitenoise-pinned://conversation/bad"))
        val gate = PinnedShortcutTapGate({ PinnedShortcutLockDecision.WAIT }, { "account-a" }, { true })
        assertNull(PinnedConversationNavigation.target(context, barePin, "account-a", locked = false))
        assertNull(PinnedConversationNavigation.target(context, badPin, "account-a", locked = false))
        assertFalse(gate.hold(barePin))
        assertFalse(gate.hold(badPin))
        assertNull(inboundProfileDataString(badPin, retainNotification = false))
    }

    /** Direct Share shortcut IDs are keyed by an install-local HMAC secret and cannot be predicted from IDs (#5135). */
    @Test
    fun conversationShortcutIdsAreInstallKeyedAndUnpredictableFromIdentifiersAlone() {
        val dirA = File(context.cacheDir, "shortcut-install-a").apply { mkdirs() }
        val dirB = File(context.cacheDir, "shortcut-install-b").apply { mkdirs() }
        val installA =
            object : ContextWrapper(context) {
                override fun getNoBackupFilesDir(): File = dirA
            }
        val installB =
            object : ContextWrapper(context) {
                override fun getNoBackupFilesDir(): File = dirB
            }
        val idA = checkNotNull(conversationShortcutId(installA, "account-a", "group-1"))
        val idARepeat = checkNotNull(conversationShortcutId(installA, "account-a", "group-1"))
        val idB = checkNotNull(conversationShortcutId(installB, "account-a", "group-1"))
        val unkeyed = checkNotNull(legacyUnkeyedConversationShortcutId("account-a", "group-1"))

        assertEquals(idA, idARepeat)
        assertNotEquals(idA, idB)
        assertNotEquals(idA, unkeyed)
        assertNotEquals(idB, unkeyed)

        // Unreadable/corrupt key storage fails closed to null rather than throwing into Compose UI.
        val brokenDir = File(context.cacheDir, "shortcut-install-broken").apply { mkdirs() }
        File(brokenDir, "conversation_shortcut_id_key").writeBytes(byteArrayOf(1, 2, 3))
        val brokenInstall =
            object : ContextWrapper(context) {
                override fun getNoBackupFilesDir(): File = brokenDir
            }
        assertNull(conversationShortcutId(brokenInstall, "account-a", "group-1"))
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
