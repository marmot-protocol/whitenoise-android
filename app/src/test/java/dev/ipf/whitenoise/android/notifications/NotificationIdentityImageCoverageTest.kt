package dev.ipf.whitenoise.android.notifications

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.localNotificationPresenterSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

private const val CONTENT_SLICE = "AppStateNotificationContent.kt"

/**
 * Invariant gate for #3311, #3505 and #3635. The behavior of most of these rules is owned by the Robolectric
 * presenter tests (NotificationConversationIdentityImageTest, NotificationIdentityShortcutBeforePostTest,
 * NotificationGroupCardPictureTest, NotificationReactorPictureTest, NotificationGroupPictureSourcesTest and the
 * state-side late-identity tests); this gate keeps only the package-wide ban and the wiring no behavior test reaches
 * yet. The rule: every rich message card uses the native conversation template and
 * carries one shared conversation identity snapshot through first post, enrichment, private contact pictures and
 * every rewrite of a live card. Its identity shortcut is published before the single first post, so even a
 * brand-new conversation's first card is a conversation, while redacted and hidden-preview cards stay generic. The
 * identity is the picture the chat list draws, each group row shows its member's own picture, and a reaction card
 * shows who reacted. #4719: a group card's picture lives only in its conversation shortcut, so no group card carries
 * a large icon that Android could draw a second time beside the message.
 */
class NotificationIdentityImageCoverageTest {
    /** #4719: only the shared identity writer sets a large icon anywhere in the notifications package. */
    @Test
    fun onlyTheIdentityWriterSetsALargeIcon() {
        val sources = notificationsRoot().listFiles().orEmpty()
        val writers = sources.filter { "setLargeIcon(" in it.readText() }.map { it.name }
        assertEquals("no other writer adds a picture", listOf("NotificationIdentityImage.kt"), writers)
    }

    /** A card written hidden forgets its shortcut snapshot, so the next rich post publishes the shortcut again. */
    @Test
    fun hiddenCardWriteForgetsTheShortcutSnapshot() {
        val payload = source("NotificationCardPublisher.kt").functionBody("previewPayload")
        assertTrue(
            "a hidden card makes the next rich post publish again",
            "conversationShortcuts::forgetShortcutSnapshot" in payload,
        )
    }

    /**
     * Local removal drops the presenter's snapshot of the removed conversation shortcut on both removal paths, off
     * the main thread and in the same publication-lock section as the platform removal, so no card publishes between
     * the two. NotificationIdentityShortcutBeforePostTest owns what forgetting the snapshot does.
     */
    @Test
    fun localRemovalForgetsTheConversationShortcutSnapshot() {
        val localRemoval = stateSource("GroupLocalRemoval.kt")
        val liveDelete = localRemoval.extensionBody("deleteGroupLocalWithClientCleanup")
        val durableCleanup = localRemoval.extensionBody("finishLocalGroupDeleteCleanup")
        assertTrue("live deletion uses the journaled path", "deleteChatGroupLocalWithRecovery(" in liveDelete)
        assertTrue("journal replay removes the shortcut", "removePinnedConversationShortcuts(" in durableCleanup)

        val lifecycle = stateSource("PinnedShortcutLifecycle.kt")
        val body = lifecycle.extensionBody("removePinnedConversationShortcuts")
        val io = body.indexOf("withContext(Dispatchers.IO)")
        val lock = body.indexOf("synchronized(UserEventNotificationGroup.mutationLock)")
        assertTrue("removal holds the lock off the main thread", io in 0 until lock)
        val section = body.substring(lock)
        val forgetAt = section.indexOf("forgetNotificationConversationShortcut(")
        assertTrue("removal forgets the snapshot inside the lock", section.indexOf("removeGroup(") in 0 until forgetAt)
        val forget = source("NotificationConversationShortcuts.kt").functionBody("forgetConversationShortcut")
        assertTrue("and so does its recency", "shortcutLastUsed.remove(" in forget)
    }

    /**
     * #3635: AppState hands the late refresh its encrypted group loader, the chat row's stored picture and peer, and
     * lock-checked URL loaders, and passes the row's peer on both message posts. The presenter and loader halves are
     * owned by behavior tests; this AppState wiring has no AppState-level test yet.
     */
    @Test
    fun appStateWiresTheLateIdentitySources() {
        val appState = appStateWithNotificationContent()
        val prepare = appState.functionBody("prepareLateNotificationIdentity")
        assertTrue(
            "the late sources carry it, from the encrypted-picture loader",
            "encryptedGroupLoader = { encryptedGroupIdentityLoader(update) }" in prepare,
        )
        val loader = appState.functionBody("encryptedGroupIdentityLoader")
        assertTrue("through the group avatar cache", "GroupAvatarImageLoader" in loader)
        val download = stateSource("GroupPictureDownload.kt").functionBody("downloadGroupPicture")
        assertTrue("and MDK's encrypted download", "downloadGroupPicture(" in loader && "downloadGroupBlossomImage(" in download)
        assertTrue("nothing decrypts behind the lock screen", "appLock.coversApp" in loader)
        assertTrue(
            "remote downloads obey device and app lock and the chat's own rule",
            "val mayRequest = notificationPicturePermission(update, checkUrl = false)" in loader &&
                "allowRemoteFetch = mayRequest" in loader &&
                "if (mayStart())" in download,
        )
        val ready = appState.functionBody("readyNotificationAvatars")
        assertTrue("the first post reads the row", ".withChatRow(item, update.accountRef)" in ready)
        assertFalse("but never a private picture", "contactAvatarOverride" in ready)
        assertTrue("the late refresh reads the row", "storedConversationIdentity(update)" in prepare)
        assertTrue(
            "unless the card already shows its stored picture",
            "storedShown = firstPost.avatars.storedConversationBitmap != null" in prepare,
        )
        val stored = appState.functionBody("lateRowIdentity")
        assertTrue("never acquiring a missing copy", "acquireMissing = false" in stored)
        assertDirectShareUsesTheRowsPeer()
        assertTrue(
            "URL pictures through the lock-checked loader with their sender",
            "latePictureLoader(url, domain, update, group)" in prepare,
        )
        assertTrue("a refresh needs a missing picture or a peer", "pictures.mayRefresh" in prepare)
        val urlLoader = appState.declaration("private fun WhiteNoiseAppState.latePictureLoader(")
        assertTrue(
            "nothing starts behind device or app lock",
            "lockCheckedPictureLoader(url, domain, { !notificationRemoteAvatarFetchAllowed() })" in urlLoader,
        )
        assertEquals(
            "both message posts pass the peer",
            2,
            appState.split("identityContact = firstPost.avatars.identityContact").size - 1,
        )
    }

    /** #3635: an enriched rewrite keeps the card's peer, and a reaction's shortcut header skips private pixels. */
    @Test
    fun enrichedRewritesKeepThePeerAndReactionHeadersSkipPrivatePixels() {
        val enriched = localNotificationPresenterSource().functionBody("postEnrichedMessagingNotification")
        assertTrue("an enriched rewrite keeps them", "contact = messaging.identityContact," in enriched)
        val directChoice = source("NotificationConversationShortcuts.kt").functionBody("directContactAvatar")
        assertTrue("the reaction header skips private contact pixels", ".takeUnless { reaction }" in directChoice)
    }

    /** An unchanged snapshot is re-read under the publication lock before only reporting use of the shortcut. */
    @Test
    fun unchangedSnapshotIsReReadUnderTheLockBeforeOnlyReportingUse() {
        val shortcuts = source("NotificationConversationShortcuts.kt")
        // The helper is expression-bodied, so read its whole declaration, lock call included.
        val start = shortcuts.indexOf("private fun reuseCachedShortcut(")
        val body = shortcuts.functionBody("reuseCachedShortcut")
        val reuse = shortcuts.substring(start, shortcuts.indexOf(body, start) + body.length)
        val report = reuse.indexOf("reportShortcutUsed(")
        val lock = reuse.lastIndexOf("synchronized(UserEventNotificationGroup.mutationLock)", report)
        val reRead = reuse.lastIndexOf("shortcutSnapshots[shortcutId] == snapshot", report)
        assertTrue("the use report re-reads the snapshot inside the lock", lock in 0 until reRead)
    }

    /** Direct Share draws a conversation's picture through the same peer rule as the chat row. */
    private fun assertDirectShareUsesTheRowsPeer() {
        assertTrue(
            "Direct Share applies the same rule",
            "avatarOverride = { account, item -> host.contactPictureOverride(account, item) }" in
                stateSource("AppLauncherShortcuts.kt"),
        )
        assertTrue(
            "through the app state's own override",
            "this@WhiteNoiseAppState.contactPictureOverride(account, item)" in stateSource("AppState.kt"),
        )
        val override = stateSource(CONTENT_SLICE).functionBody("contactPictureOverride")
        assertTrue("through the same peer", "item.privatePictureContact()" in override)
    }

    /** One declaration from its [header] to the blank line that ends it, for expression-bodied functions. */
    private fun String.declaration(header: String): String {
        val start = indexOf(header)
        require(start >= 0) { "Missing $header" }
        val end = indexOf("\n\n", start).takeIf { it >= 0 } ?: length
        return substring(start, end)
    }

    /** AppState together with its notification content slice, where the notification identity paths live. */
    private fun appStateWithNotificationContent(): String = stateSource("AppState.kt") + stateSource(CONTENT_SLICE)

    /** Reads one state source by file name. */
    private fun stateSource(name: String): String = File(notificationsRoot().parentFile, "state/$name").readText()

    /** Body of an extension function such as `fun Receiver.name(...)`, which [functionBody] does not match. */
    private fun String.extensionBody(name: String): String {
        val start =
            Regex("""\bfun\s+[\w.]+\.${Regex.escape(name)}\s*\(""").find(this)?.range?.last
                ?: error("Missing extension function $name")
        val parameters = kotlinBlockFrom(start, "parameters for $name", opening = '(', closing = ')')
        return kotlinBlockFrom(start + parameters.length, "function $name", searchForOpening = true)
    }

    /** Reads one notifications source by file name. */
    private fun source(name: String): String = File(notificationsRoot(), name).readText()

    /** The notifications package, whether Gradle runs from the module or the repository. */
    private fun notificationsRoot(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/notifications"),
            File("app/src/main/java/dev/ipf/whitenoise/android/notifications"),
        ).firstOrNull { it.exists() } ?: error("Missing notifications source root")
}
