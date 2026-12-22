package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/** Real-file checkpoint persistence, owner isolation, and replacement failure behavior. */
class AttachmentRemovalCursorStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    /** Exact labels and normalized native IDs survive reconstruction with an opaque cursor. */
    @Test
    fun roundTripUsesExactOwnerAndOpaqueCursor() {
        val root = temporary.newFolder()
        val store = AttachmentRemovalCursorStore(root)
        val owner = AttachmentRemovalOwner(" A|: ", " ABCDEF ")
        val cursor = "opaque|\u0000:Cursor/é"
        store.commit(owner, cursor)
        assertEquals(cursor, AttachmentRemovalCursorStore(root).read(AttachmentRemovalOwner(" A|: ", "abcdef")))
        assertNull(store.read(AttachmentRemovalOwner("A|:", "abcdef")))
        assertNull(store.read(AttachmentRemovalOwner(" a|: ", "abcdef")))
        assertNull(store.read(AttachmentRemovalOwner(" A|: ", "another")))
    }

    /** Atomic replacement failure leaves the prior durable checkpoint unchanged and no temporary record. */
    @Test
    fun failedReplacementPreservesOldCheckpoint() {
        val root = temporary.newFolder()
        val owner = AttachmentRemovalOwner("A", "aa")
        AttachmentRemovalCursorStore(root).commit(owner, "old")
        val failing = AttachmentRemovalCursorStore(root) { _, _ -> throw IOException("replace refused") }
        assertThrows(IOException::class.java) { failing.commit(owner, "new") }
        assertEquals("old", AttachmentRemovalCursorStore(root).read(owner))
        assertEquals(1, root.walkTopDown().count { it.isFile })
    }

    /** A retired lifecycle cannot create a checkpoint after cleanup. */
    @Test
    fun retiredCommitCannotRecreateClearedCursor() {
        val store = AttachmentRemovalCursorStore(temporary.newFolder())
        val owner = AttachmentRemovalOwner("A", "aa")
        store.commit(owner, "old")
        store.clear(owner)
        assertThrows(IllegalStateException::class.java) { store.commit(owner, "late") { false } }
        assertNull(store.read(owner))
    }

    /** Sign-out deletion preserves unrelated labels, including labels sharing prefixes or punctuation. */
    @Test
    fun residueRemovalUsesExactLabelsAndClearAllDeletesFiles() {
        val root = temporary.newFolder()
        val store = AttachmentRemovalCursorStore(root)
        val a = AttachmentRemovalOwner("A", "aa")
        val reused = AttachmentRemovalOwner("A", "bb")
        val b = AttachmentRemovalOwner("A|B", "bb")
        listOf(a, reused, b).forEach { store.commit(it, "cursor") }
        store.removeAccounts(AccountResidueMatch.departing("A", "aa"))
        assertNull(store.read(a))
        assertNull(store.read(reused))
        assertEquals("cursor", store.read(b))
        store.clearAll()
        assertNull(store.read(b))
        assertFalse(root.walkTopDown().any { it.isFile })
    }

    /** A corrupt checkpoint becomes a missing cursor, forcing reconciliation instead of blocking forever. */
    @Test
    fun malformedCheckpointIsCheckedDeletedOnReadAndCleanup() {
        val root = temporary.newFolder()
        val store = AttachmentRemovalCursorStore(root)
        val owner = AttachmentRemovalOwner("A", "aa")
        store.commit(owner, "old")
        root.walkTopDown().single { it.extension == "cursor" }.writeText("broken")
        assertNull(store.read(owner))
        store.commit(owner, "new")
        root.walkTopDown().single { it.extension == "cursor" }.writeText("broken")
        store.removeAccounts(AccountResidueMatch.departing("A", "aa"))
        assertFalse(root.walkTopDown().any { it.isFile })
    }

    /** Failure to serialize a replacement never destroys the previous file. */
    @Test
    fun failedSerializationPreservesOldCheckpoint() {
        val store = AttachmentRemovalCursorStore(temporary.newFolder())
        val owner = AttachmentRemovalOwner("A", "aa")
        store.commit(owner, "old")
        assertThrows(IOException::class.java) { store.commit(owner, "x".repeat(70_000)) }
        assertEquals("old", store.read(owner))
    }

    /** Clear handles dangling symlinks and already-deleted files idempotently without TOCTOU failures. */
    @Test
    fun clearUnlinksDanglingSymlinkAndToleratesMissingFiles() {
        val root = temporary.newFolder()
        val store = AttachmentRemovalCursorStore(root)
        val owner = AttachmentRemovalOwner("A", "aa")
        store.commit(owner, "old")
        val cursorDir = java.io.File(root, "attachment-removal-cursors-v1")
        val dangling = java.io.File(cursorDir, "dangling.cursor").toPath()
        java.nio.file.Files
            .createSymbolicLink(dangling, java.io.File(root, "missing-target").toPath())
        store.clearAll()
        assertFalse(
            java.nio.file.Files
                .exists(dangling, java.nio.file.LinkOption.NOFOLLOW_LINKS),
        )
        store.clear(owner)
        store.clearAll()
    }
}
