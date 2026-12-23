package dev.ipf.whitenoise.android.media

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import dev.ipf.marmotkit.AttachmentBodyRemovalFfi
import dev.ipf.marmotkit.AttachmentBodyRemovalStateFfi
import dev.ipf.whitenoise.android.FileProviderStrategyCacheRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy

/** Durable staged-body removal does not lose ownership on holds, unlink failure, restart, or index overflow. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SharedAttachmentBodyRemovalTest {
    @get:Rule val strategyCache = FileProviderStrategyCacheRule()
    private val context: Context = RuntimeEnvironment.getApplication()

    /** Removal unlinks a held path immediately, while an already-open descriptor can finish its read. */
    @Test
    fun heldCopyIsUnlinkedBeforeAcknowledgement() =
        runBlocking {
            val file = tracked("held", "alice", "group", "display", "source", 3)
            holdCacheFileInUse(file)
            try {
                file.inputStream().use { descriptor ->
                    removeSharedAttachmentBodies(context, "alice", listOf(removal("other-display", "source", 3)))
                    assertFalse(file.exists())
                    assertEquals("plaintext", descriptor.readBytes().decodeToString())
                    assertTrue(readTrackedEntries(context).isEmpty())
                }
            } finally {
                releaseCacheFileInUse(file)
            }
        }

    /** Persisted ownership matches source aliases and original slots while isolating accounts and groups. */
    @Test
    fun durableOwnershipMatchesOnlyRequestedAccountGroupAndSourceSlot() =
        runBlocking {
            val removed = tracked("removed", "alice", "group", "old-display", "source", 3)
            val otherSlot = tracked("slot", "alice", "group", "old-display", "source", 1)
            val otherGroup = tracked("group", "alice", "other-group", "old-display", "source", 3)
            val otherAccount = tracked("account", "bob", "group", "old-display", "source", 3)
            stagedMessageFenceGenerations.clear()
            stagedBodyTokens.clear()

            removeSharedAttachmentBodies(context, "alice", listOf(removal("new-display", "source", 3)))

            assertFalse(removed.exists())
            assertTrue(listOf(otherSlot, otherGroup, otherAccount).all(File::exists))
            assertEquals(3, readTrackedEntries(context).size)
        }

    /** Every native removal state retires its derivative; none authorizes keeping an old staged copy. */
    @Test
    fun everyRemovalStateUnlinksItsCopy() =
        runBlocking {
            AttachmentBodyRemovalStateFfi.entries.forEachIndexed { index, state ->
                val file = tracked("state-$index", "alice", "group", "display", "source", index)
                removeSharedAttachmentBodies(context, "alice", listOf(removal("display", "source", index, state)))
                assertFalse(file.exists())
            }
        }

    /** A failed unlink keeps its durable record and the same journal request succeeds after the failure clears. */
    @Test
    fun failedUnlinkPreservesOwnershipForRetry() =
        runBlocking {
            val file = tracked("blocked", "alice", "group", "display", "source", 3)
            assertTrue(file.delete())
            assertTrue(file.mkdir())
            val obstruction = File(file, "obstruction").apply { writeText("busy") }
            val request = listOf(removal("display", "source", 3))

            val error = runCatching { removeSharedAttachmentBodies(context, "alice", request) }.exceptionOrNull()
            assertTrue(error is IOException)
            assertEquals(file.name, readTrackedEntries(context).single().fileName)
            assertTrue(obstruction.delete())
            removeSharedAttachmentBodies(context, "alice", request)
            assertFalse(file.exists())
            assertTrue(readTrackedEntries(context).isEmpty())
        }

    /** Failed persistence blocks acknowledgement even after bytes disappear; replay commits the remaining index. */
    @Test
    fun failedIndexCommitBlocksAcknowledgementAndReplaysMissingFile() =
        runBlocking {
            val file = tracked("commit", "alice", "group", "display", "source", 3)
            val request = listOf(removal("display", "source", 3))
            val failure = runCatching { removeSharedAttachmentBodies(FailingCommitContext(context), "alice", request) }
            assertTrue(failure.exceptionOrNull() is IOException)
            assertFalse(file.exists())
            assertEquals(file.name, readTrackedEntries(context).single().fileName)

            removeSharedAttachmentBodies(context, "alice", request)
            assertTrue(readTrackedEntries(context).isEmpty())
        }

    /** Account reconciliation catches interrupted unindexed attachment writes while preserving drafts and exports. */
    @Test
    fun resetIncludesOwnedUnindexedCopiesAndPreservesUnrelatedFiles() =
        runBlocking {
            val indexed = tracked("indexed", "alice", "group", "display", "source", 3)
            val unindexed = file("alice", "document_orphan.pdf")
            val legacy =
                File(unindexed.parentFile, legacySharedPlaintextPrefix("alice") + "share_old.mp4")
                    .apply { writeText("legacy") }
            val draft = file("alice", "collection-${"b".repeat(32)}-0.jpg")
            val export = file("alice", "transcript_export.txt")
            val profile = file("alice", "profile_card_1.png")
            val other = tracked("other", "bob", "group", "display", "source", 3)
            val otherOrphan = file("bob", "document_orphan.pdf")

            resetSharedAttachmentBodies(context, "alice")

            assertTrue(listOf(indexed, unindexed, legacy).none(File::exists))
            assertTrue(listOf(draft, export, profile, other, otherOrphan).all(File::exists))
            assertEquals(other.name, readTrackedEntries(context).single().fileName)
        }

    /** An expired body token cannot republish after reconciliation, but a newly admitted read may stage again. */
    @Test
    fun staleProducerCannotPublishAndFreshProducerCan() =
        runBlocking {
            val token = requireNotNull(AttachmentBodyFence.capture("alice"))
            AttachmentBodyFence.advance("alice")
            resetSharedAttachmentBodies(context, "alice")
            val stale = file("alice", "message_stale.txt")
            val failure =
                runCatching {
                    recordSharedMediaMessageFile(
                        context,
                        stale,
                        "display",
                        attachmentIndex = 3,
                        ownership = SharedMediaOwnership("alice", "group", "source"),
                        bodyToken = token,
                    )
                }
            assertTrue(failure.exceptionOrNull() is IOException)
            assertFalse(stale.exists())
            val fresh = tracked("fresh", "alice", "group", "display", "source", 3)
            assertTrue(fresh.exists())
            assertNotNull(readTrackedEntries(context).single())
        }

    /** Capacity pressure unlinks a held oldest copy instead of losing its record while bytes survive. */
    @Test
    fun capacityEvictionUnlinksHeldOldestCopy() {
        val oldest = seedFullIndex()
        holdCacheFileInUse(oldest)
        try {
            val incoming = tracked("incoming", "alice", "group", "incoming", "incoming", 0)
            assertFalse(oldest.exists())
            assertTrue(incoming.exists())
            assertEquals(512, readTrackedEntries(context).size)
            assertFalse(readTrackedEntries(context).any { it.fileName == oldest.name })
        } finally {
            releaseCacheFileInUse(oldest)
        }
    }

    /** An undeletable oldest copy stays indexed, and an incoming copy is rejected without exceeding capacity. */
    @Test
    fun capacityUnlinkFailureRetainsRetryRecord() {
        val oldest = seedFullIndex()
        assertTrue(oldest.delete())
        assertTrue(oldest.mkdir())
        File(oldest, "obstruction").writeText("busy")
        oldest.setLastModified(1)
        val failure = runCatching { tracked("incoming", "alice", "group", "incoming", "incoming", 0) }
        assertTrue(failure.exceptionOrNull() is IOException)
        assertEquals(512, readTrackedEntries(context).size)
        assertTrue(readTrackedEntries(context).any { it.fileName == oldest.name })
        assertFalse(filePath("alice", "message_incoming.txt").exists())
    }

    /** Owned staging fails closed when bodyToken is null or belongs to a different account. */
    @Test
    fun ownedRecordFailsClosedOnNullOrWrongAccountToken() {
        val wrongToken = requireNotNull(AttachmentBodyFence.capture("bob"))
        listOf(null, wrongToken).forEachIndexed { index, token ->
            val staged = file("alice", "message_invalid_$index.txt")
            val failure =
                runCatching {
                    recordSharedMediaMessageFile(
                        context,
                        staged,
                        "display",
                        attachmentIndex = 0,
                        ownership = SharedMediaOwnership("alice", "group", "source"),
                        bodyToken = token,
                    )
                }
            assertTrue(failure.exceptionOrNull() is IOException)
            assertFalse(staged.exists())
        }
        assertTrue(readTrackedEntries(context).isEmpty())
    }

    /** A failed unlink during fence rejection keeps the entry indexed so journal replay removes it. */
    @Test
    fun failedFenceRejectionUnlinkKeepsEntryDurableForReplay() =
        runBlocking {
            val staleToken = requireNotNull(AttachmentBodyFence.capture("alice"))
            AttachmentBodyFence.advance("alice")
            val staged = file("alice", "message_stuck_reject.txt")
            assertTrue(staged.delete())
            assertTrue(staged.mkdir())
            val blocker = File(staged, "busy").apply { writeText("lock") }
            val failure =
                runCatching {
                    recordSharedMediaMessageFile(
                        context,
                        staged,
                        "display",
                        attachmentIndex = 3,
                        ownership = SharedMediaOwnership("alice", "group", "source"),
                        bodyToken = staleToken,
                    )
                }
            assertTrue(failure.exceptionOrNull() is IOException)
            assertEquals(staged.name, readTrackedEntries(context).single().fileName)
            assertTrue(blocker.delete())
            removeSharedAttachmentBodies(context, "alice", listOf(removal("display", "source", 3)))
            assertFalse(staged.exists())
            assertTrue(readTrackedEntries(context).isEmpty())
        }

    /** Missing-file pruning retains an entry when grant-cleanup persistence still fails. */
    @Test
    fun missingFilePruningPreservesPendingGrantCleanupRetry() {
        val staged = tracked("grant-retry", "alice", "group", "display", "source", 3)
        assertTrue(staged.delete())
        val failingGrantContext = FailingRevokeAndCommitContext(context)
        pruneMissingSharedMediaIndexEntries(failingGrantContext)
        assertEquals(staged.name, readTrackedEntries(context).single().fileName)

        pruneMissingSharedMediaIndexEntries(context)
        assertTrue(readTrackedEntries(context).isEmpty())
    }

    /** Reset continues unlinking remaining account files after encountering an undeletable entry. */
    @Test
    fun resetContinuesUnlinkingRemainingFilesAfterFirstFailure() =
        runBlocking {
            val blocked = tracked("blocked", "alice", "group", "display", "source", 0)
            val deletable = tracked("deletable", "alice", "group", "display", "source", 1)
            val unindexed = file("alice", "document_other.pdf")
            assertTrue(blocked.delete())
            assertTrue(blocked.mkdir())
            val blocker = File(blocked, "busy").apply { writeText("lock") }
            try {
                val failure = runCatching { resetSharedAttachmentBodies(context, "alice") }
                assertTrue(failure.exceptionOrNull() is IOException)
                assertFalse(deletable.exists())
                assertFalse(unindexed.exists())
            } finally {
                blocker.delete()
                blocked.delete()
            }
        }

    /** Message purge clears stagedBodyTokens alongside stagedMessageFenceGenerations. */
    @Test
    fun purgeTrackedSharedMediaClearsStagedBodyTokens() =
        runBlocking {
            val staged = tracked("purge-token", "alice", "group", "display-purge", "source-purge", 0)
            assertTrue(stagedBodyTokens.containsKey(staged.name))
            purgeMessageSharedPlaintext(context, setOf("display-purge"))
            assertFalse(stagedBodyTokens.containsKey(staged.name))
        }

    /** Filenames containing the index field delimiter are rejected before persistence. */
    @Test
    fun delimiterInFilenameIsRejectedOnWrite() {
        val entry = TrackedSharedMediaEntry("bad|name.txt", "msg", "sha", 0)
        assertTrue(runCatching { entry.encode() }.exceptionOrNull() is IllegalArgumentException)
        val badFile = File(File(context.cacheDir, MediaCacheDirs.SHARED), "bad|name.txt")
        val failure =
            runCatching {
                recordSharedMediaMessageFile(
                    context,
                    badFile,
                    "display",
                    attachmentIndex = 0,
                    ownership = SharedMediaOwnership("alice", "group", "source"),
                    bodyToken = requireNotNull(AttachmentBodyFence.capture("alice")),
                )
            }
        assertTrue(failure.exceptionOrNull() is IOException)
    }

    /** Corrupt shared-media index is preserved instead of overwritten when rejected staging cannot unlink. */
    @Test
    fun corruptIndexIsPreservedWhenRejectedStagingUnlinkFails() {
        val prefs = context.getSharedPreferences(WIPE_PREFERENCES, Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putStringSet(SHARED_MEDIA_MESSAGE_INDEX, setOf("corrupt-unparseable-entry")).commit())
        val staleToken = requireNotNull(AttachmentBodyFence.capture("alice"))
        AttachmentBodyFence.advance("alice")
        val staged = file("alice", "message_corrupt_preserve.txt")
        assertTrue(staged.delete())
        assertTrue(staged.mkdir())
        val blocker = File(staged, "busy").apply { writeText("lock") }
        try {
            val failure =
                runCatching {
                    recordSharedMediaMessageFile(
                        context,
                        staged,
                        "display",
                        attachmentIndex = 3,
                        ownership = SharedMediaOwnership("alice", "group", "source"),
                        bodyToken = staleToken,
                    )
                }
            assertTrue(failure.exceptionOrNull() is IOException)
            assertEquals(setOf("corrupt-unparseable-entry"), prefs.getStringSet(SHARED_MEDIA_MESSAGE_INDEX, null))
            assertTrue(runCatching { readTrackedEntries(context) }.exceptionOrNull() is IOException)
        } finally {
            blocker.delete()
            staged.delete()
            prefs.edit().remove(SHARED_MEDIA_MESSAGE_INDEX).commit()
        }
    }

    /** Forgetting missing shared files runs under the index lock and keeps pending grant-cleanup retries. */
    @Test
    fun forgetSharedMediaMessageFilesPreservesPendingGrantCleanupRetry() {
        val staged = tracked("forget-grant", "alice", "group", "display", "source", 3)
        assertTrue(staged.delete())
        forgetSharedMediaMessageFiles(FailingRevokeAndCommitContext(context), listOf(staged))
        assertEquals(staged.name, readTrackedEntries(context).single().fileName)

        forgetSharedMediaMessageFiles(context, listOf(staged))
        assertTrue(readTrackedEntries(context).isEmpty())
    }

    /** Failed multi-attachment share staging unprotects and deletes every staged copy cleanly. */
    @Test
    fun failedShareStagingCleansUpProtectedFilesWithoutLeaks() =
        runBlocking {
            val pending =
                dev.ipf.whitenoise.android.state.PendingAttachment(
                    plaintextBytes = "hello".toByteArray(),
                    mediaType = "text/plain",
                    fileName = "first.txt",
                )
            val sources =
                listOf(
                    dev.ipf.whitenoise.android.ui.conversation.media.MessageShareAttachmentSource.Retained(
                        attachmentIndex = 0,
                        attachment = pending,
                        messageIdHex = "disp-share",
                        ownership = SharedMediaOwnership("alice", "group", "src-share"),
                    ),
                    dev.ipf.whitenoise.android.ui.conversation.media.MessageShareAttachmentSource.Retained(
                        attachmentIndex = 1,
                        attachment = pending.copy(fileName = "second.txt"),
                        messageIdHex = "disp-share",
                        ownership = SharedMediaOwnership("alice", "group", "src-share"),
                    ),
                )
            val failure =
                runCatching {
                    dev.ipf.whitenoise.android.ui.conversation.media.stageMessageShareStreams(
                        context = context,
                        accountRef = "alice",
                        sources = sources,
                    ) { source ->
                        if (source.attachmentIndex == 1) throw IOException("simulated second attachment read failure")
                        AttachmentPlaintext.Bytes("hello".toByteArray())
                    }
                }
            assertTrue(failure.exceptionOrNull() is IOException)
            val sharedDir = File(context.cacheDir, MediaCacheDirs.SHARED)
            assertTrue(sharedDir.listFiles().orEmpty().none { it.name.contains("message_") })
            assertTrue(readTrackedEntries(context).isEmpty())
        }

    /** Seeds the durable index directly so the capacity behavior needs only one staging transaction. */
    private fun seedFullIndex(): File {
        val files = (0 until 512).map { file("alice", "message_seed-$it.txt").apply { setLastModified(100L + it) } }
        assertTrue(writeTrackedEntries(context, files.map { TrackedSharedMediaEntry(it.name, "message-tag", "", 0) }))
        return files.first()
    }

    /** Stages a source-owned body with its current account fence. */
    @Suppress("LongParameterList")
    private fun tracked(
        name: String,
        account: String,
        group: String,
        display: String,
        source: String,
        index: Int,
    ): File =
        file(account, "message_$name.txt").also {
            recordSharedMediaMessageFile(
                context,
                it,
                display,
                attachmentIndex = index,
                ownership = SharedMediaOwnership(account, group, source),
                bodyToken = requireNotNull(AttachmentBodyFence.capture(account)),
            )
        }

    /** Creates one owner-prefixed staged file. */
    private fun file(
        account: String,
        name: String,
    ): File =
        filePath(account, name).apply {
            parentFile?.mkdirs()
            writeText("plaintext")
        }

    /** Resolves a path without creating bytes, allowing rejection assertions. */
    private fun filePath(
        account: String,
        name: String,
    ): File = File(File(context.cacheDir, MediaCacheDirs.SHARED), sharedPlaintextPrefix(context, account) + name)

    /** Builds a removal with the original source index and an independently changeable display alias. */
    private fun removal(
        display: String,
        source: String,
        index: Int,
        state: AttachmentBodyRemovalStateFfi = AttachmentBodyRemovalStateFfi.REMOVED,
    ) = AttachmentBodyRemovalFfi("group", display, source, index.toUInt(), state)

    /** Models durable index commit failure without changing the last successfully committed preference contents. */
    private open class FailingCommitContext(
        base: Context,
    ) : ContextWrapper(base) {
        /** Wraps only the staged-media index preferences; all Android provider behavior delegates normally. */
        override fun getSharedPreferences(
            name: String?,
            mode: Int,
        ): SharedPreferences {
            val delegate = super.getSharedPreferences(name, mode)
            if (name != WIPE_PREFERENCES) return delegate
            return Proxy.newProxyInstance(
                SharedPreferences::class.java.classLoader,
                arrayOf(SharedPreferences::class.java),
            ) { _, method, args ->
                if (method.name == "edit") {
                    failingEditor(delegate.edit())
                } else {
                    method.invoke(delegate, *(args ?: emptyArray()))
                }
            } as SharedPreferences
        }

        /** Preserves fluent editor calls while failing the commit before it mutates storage. */
        private fun failingEditor(editor: SharedPreferences.Editor): SharedPreferences.Editor =
            Proxy.newProxyInstance(
                SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java),
            ) { proxy, method, args ->
                if (method.name == "commit") {
                    false
                } else {
                    method.invoke(editor, *(args ?: emptyArray())).let { if (it === editor) proxy else it }
                }
            } as SharedPreferences.Editor
    }

    /** Fails both grant revocation and durable preference persistence to test missing-file retry retention. */
    private class FailingRevokeAndCommitContext(
        base: Context,
    ) : FailingCommitContext(base) {
        override fun revokeUriPermission(
            uri: android.net.Uri?,
            modeFlags: Int,
        ): Unit = throw SecurityException("injected revoke failure")
    }
}
