package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Long-lived session and process maps drop entries whose owner is gone: an account boundary, a finished download, an
 * ended session or the last user of a lock. Each owner keeps the pruning path this gate reads, so a map cannot go back
 * to growing for the life of the process.
 */
class StaleOwnershipMapCoverageTest {
    private fun source(path: String) = appModuleSource("src/main/java/dev/ipf/whitenoise/android/$path")

    /** Reader-parked downloads live in the account-scoped registry, so every account boundary clears them. */
    @Test
    fun readerParkedDownloadsAreClearedWithTheAccountScopedCaches() {
        val declaration = source("state/AppState.kt").lines().single { "val readerParkedDownloads" in it }
        assertTrue(declaration, "ScopedSet<String>(accountScopedCaches," in declaration)
    }

    /** An upload lock is counted per user and removed with the last one, never while a waiter holds it. */
    @Test
    fun emojiUploadLocksAreRemovedWithTheirLastUser() {
        val sending = source("state/CustomEmojiSending.kt")
        val creations = Regex("""locks\.getOrPut""").findAll(sending).count()
        assertEquals("locks are created only by the counted helper", 1, creations)
        val helper =
            sending
                .substringAfter("private suspend fun <T> withChatLock")
                .substringBefore("/** How many chats")
        assertTrue(helper, "it.users++" in helper && "--lock.users == 0" in helper && "locks.remove(key)" in helper)
    }

    /** Signing out or wiping an account drops its outgoing draft conversations. */
    @Test
    fun accountTeardownForgetsOutgoingDrafts() {
        val teardown = source("state/AppStateCaptureOwners.kt").functionBody("purgeCaptureDrafts")
        assertTrue(teardown, "outgoingDrafts.forgetAccount(account)" in teardown)
        assertTrue("conversations.keys.removeIf" in source("media/OutgoingDraftRegistry.kt"))
    }

    /** Leaving or losing a chat drops its outgoing drafts unless a send of the chat still runs. */
    @Test
    fun chatRemovalForgetsOutgoingDrafts() {
        val removal = source("state/AppStateCaptureOwners.kt").functionBody("retireCaptureTarget")
        assertTrue(removal, "outgoingDrafts.forgetConversation(account, groupIdHex)" in removal)
        val forget = source("media/OutgoingDraftRegistry.kt").functionBody("forgetConversation")
        assertTrue(forget, "hasRunningSend()" in forget && "retireAll()" in forget)
    }

    /** Every signed-in account's decoded stickers share one budget, which releases an account's images with it. */
    @Test
    fun stickerImagesShareOneBudgetAcrossAccounts() {
        val actions = source("state/StickerConversationActions.kt")
        val budgets = Regex("""StickerImages<\w+>\(""").findAll(actions).count()
        assertEquals("one sticker image budget per process", 1, budgets)
        val registry = actions.substringAfter("internal class AccountStickerRegistry")
        assertTrue("images.forget(account)" in registry.functionBody("forget"))
        assertFalse("an account must not get a budget of its own", Regex("""maxBytes\s*=""").containsMatchIn(actions))
        assertTrue("stickers.trimMemory(trim)" in source("state/AppState.kt").functionBody("trimPresentationMemory"))
    }

    /** A purged account's voice-note session bookkeeping goes with its drafts. */
    @Test
    fun voiceSessionBookkeepingIsPrunedWithThePurgedAccount() {
        val owner = source("audio/VoiceNoteSessionOwner.kt")
        assertTrue("forgetAccountSessions(accountRef)" in owner.functionBody("purgeAccountDrafts"))
        val forget = owner.functionBody("forgetAccountSessions")
        listOf("recovered", "chatNames", "bindingVersions").forEach { map ->
            assertTrue("$map is not pruned", map in forget)
        }
        assertEquals(
            "a consumed draft forgets its restored file",
            2,
            Regex("""restoredFiles\.remove\(key\)""")
                .findAll(owner.functionBody("consume") + owner.functionBody("consumeForQueue"))
                .count(),
        )
    }

    /** Scroll positions are held in the bounded recency map rather than an open-ended state map. */
    @Test
    fun conversationScrollSnapshotsAreBounded() {
        val process = source("ui/navigation/MainShellProcessState.kt")
        assertTrue("conversationScrollSnapshots = ConversationScrollSnapshots()" in process)
        assertTrue("while (saveOrder.size > capacity)" in source("ui/navigation/ConversationScrollSnapshots.kt"))
    }

    /** A sticker failure is recorded only through the bounded path. */
    @Test
    fun stickerFailuresAreRecordedOnlyThroughTheBoundedPath() {
        val stickers = source("state/Stickers.kt")
        assertEquals(1, Regex("""failures\.add\(""").findAll(stickers).count())
        assertTrue("failures.size > MAX_FAILURES" in stickers.functionBody("recordFailure"))
        val cache = stickers.substringAfter("class StickerAssetCache")
        assertFalse("Failures use an unbounded set", Regex("""\bHashSet<StickerKey>\(\)""").containsMatchIn(cache))
    }
}
