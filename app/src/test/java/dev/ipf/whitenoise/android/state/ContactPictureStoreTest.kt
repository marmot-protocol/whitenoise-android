package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import dev.ipf.whitenoise.android.GatedPreferenceCommits
import dev.ipf.whitenoise.android.readWithoutWaiting
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Real private files and SharedPreferences exercise durable ownership, atomic editing and cleanup. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ContactPictureStoreTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val preferences get() = context.getSharedPreferences("private-picture-test", Context.MODE_PRIVATE)
    private val root get() = File(context.noBackupFilesDir, "pictures-test")
    private val store get() = ContactPictureStore(preferences, root)

    /** Recreation uses normalized identities while keeping equal contacts in separate accounts isolated. */
    @Test fun normalizedOwnerAndContactPersistWithoutSharingPictures() {
        save(" personal ", " AA ", Color.RED)
        save("work", "aa", Color.BLUE)
        val restored = ContactPictureStore(preferences, root)
        val a = checkNotNull(restored.reference("personal", "aa"))
        val b = checkNotNull(restored.reference("work", "AA"))
        assertNotEquals(a, b)
        assertArrayEquals(contactPicturePng(Color.RED), restored.read(a))
        assertArrayEquals(contactPicturePng(Color.BLUE), restored.read(b))
        assertNull(restored.reference("personal", "bb"))
        assertFalse(root.walkTopDown().any { it.name.contains("personal") || it.name.contains("work") })
        assertFalse(a.cacheKey.contains(root.absolutePath))
    }

    /** Picture, nickname and notes become visible together; replaced bytes have no durable owner. */
    @Test fun replacementAndClearCommitAllFieldsAndLeaveNoOrphan() {
        save("a", "contact", Color.RED)
        val old = checkNotNull(store.reference("a", "contact"))
        assertTrue(
            store.save(
                "a",
                "contact",
                " New name ",
                " New note ",
                ContactPictureChange.Replace(contactPicturePng(Color.BLUE)),
            ) { true },
        )
        val current = checkNotNull(store.reference("a", "contact"))
        assertNotEquals(old, current)
        assertNull(store.read(old))
        assertEquals(1, root.walkTopDown().count(File::isFile))
        assertEquals("New name", ContactNicknamePreferences.readNickname(preferences, "a", "contact"))
        assertEquals("New note", ContactNotesPreferences.readNotes(preferences, "a", "contact"))
        assertTrue(store.save("a", "contact", "", "", ContactPictureChange.Clear) { true })
        assertNull(store.reference("a", "contact"))
        assertNull(ContactNicknamePreferences.readNickname(preferences, "a", "contact"))
        assertEquals(0, root.walkTopDown().count(File::isFile))
    }

    /** Persists exact emoji in each account and clears only the edited account's nickname. */
    @Test
    fun editorKeepsEmojiNicknameAfterReopeningTheStore() {
        assertTrue(store.save("personal", "contact", "Ⓜ️", "", ContactPictureChange.Keep) { true })
        assertTrue(store.save("work", "contact", "🉐", "", ContactPictureChange.Keep) { true })

        val reopened = ContactPictureStore(preferences, root)
        assertEquals("Ⓜ️", reopened.records.nickname("personal", "contact"))
        assertEquals("🉐", reopened.records.nickname("work", "contact"))

        assertTrue(reopened.save("personal", "contact", "", "", ContactPictureChange.Keep) { true })
        assertNull(store.records.nickname("personal", "contact"))
        assertEquals("🉐", store.records.nickname("work", "contact"))
    }

    /** Revoked editor admission and malformed image bytes cannot partially replace saved private details. */
    @Test fun staleOwnerAndInvalidPixelsPreserveAllPreviousFields() {
        save("a", "contact", Color.RED)
        val old = store.reference("a", "contact")
        var checks = 0
        assertFalse(
            store.save(
                "a",
                "contact",
                "Changed",
                "Changed",
                ContactPictureChange.Replace(contactPicturePng(Color.BLUE)),
            ) { ++checks == 1 },
        )
        assertEquals(old, store.reference("a", "contact"))
        assertEquals("Saved name", ContactNicknamePreferences.readNickname(preferences, "a", "contact"))
        assertThrows(IllegalArgumentException::class.java) {
            store.save("a", "contact", "Changed", "Changed", ContactPictureChange.Replace(byteArrayOf(1))) { true }
        }
        assertEquals(1, root.walkTopDown().count(File::isFile))
    }

    /** Account cleanup survives recreation and preserves accounts whose labels share a prefix. */
    @Test fun cleanupIsDurableAndPrefixSafeAndRemovesInterruptedFiles() {
        save("a", "contact", Color.RED)
        save("ab", "contact", Color.BLUE)
        val removed = checkNotNull(store.reference("a", "contact"))
        val retained = checkNotNull(store.reference("ab", "contact"))
        File(File(root, removed.owner), "interrupted.tmp").writeBytes(byteArrayOf(1))
        store.cleanOrphans()
        assertEquals(2, root.walkTopDown().count(File::isFile))
        assertTrue(store.clearAccount("a"))
        val restored = ContactPictureStore(preferences, root)
        assertNull(restored.reference("a", "contact"))
        assertNull(restored.read(removed))
        assertArrayEquals(contactPicturePng(Color.BLUE), restored.read(retained))
        assertEquals(1, root.walkTopDown().count(File::isFile))
    }

    /** A filesystem failure cannot interrupt teardown once durable picture ownership is revoked. */
    @Test fun failedDirectoryDeletionLeavesOnlyUnreadableOrphansForMaintenance() {
        for (throwOnDelete in listOf(false, true)) {
            save("a", "contact", Color.RED)
            save("ab", "contact", Color.BLUE)
            val removed = checkNotNull(store.reference("a", "contact"))
            val retained = checkNotNull(store.reference("ab", "contact"))
            val failing =
                ContactPictureStore(preferences, root) {
                    if (throwOnDelete) throw SecurityException("storage unavailable")
                    false
                }
            clearContactPrivateDetails(preferences, "a", failing)
            assertNull(store.reference("a", "contact"))
            assertNull(store.read(removed))
            assertNull(ContactNicknamePreferences.readNickname(preferences, "a", "contact"))
            assertNull(ContactNotesPreferences.readNotes(preferences, "a", "contact"))
            assertTrue(File(File(root, removed.owner), removed.fileName).exists())
            val restored = ContactPictureStore(preferences, root)
            restored.cleanOrphans()
            assertFalse(File(File(root, removed.owner), removed.fileName).exists())
            assertArrayEquals(contactPicturePng(Color.BLUE), restored.read(retained))
        }
    }

    /** Unavailable bytes fall back at read time without silently changing the saved user choice. */
    @Test fun missingCorruptAndOversizedFilesDoNotEraseTheRecord() {
        save("a", "contact", Color.RED)
        val ref = checkNotNull(store.reference("a", "contact"))
        val file = File(File(root, ref.owner), ref.fileName)
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertNull(store.read(ref))
        file.writeBytes(ByteArray(ContactPictureStore.MAX_BYTES + 1))
        assertNull(store.read(ref))
        file.delete()
        assertNull(store.read(ref))
        assertEquals(ref, store.reference("a", "contact"))
    }

    /** A failed durable commit restores the already-mutated SharedPreferences memory map before readers resume. */
    @Test fun failedDiskCommitRestoresAllFieldsAndRetainsTheOldImage() {
        save("a", "contact", Color.RED)
        val ref = store.reference("a", "contact")
        val failing =
            ContactPictureStore(
                object : SharedPreferences by preferences {
                    /** Hands out an editor whose commits always report failure. */
                    override fun edit(): SharedPreferences.Editor = FailedEditor(preferences.edit())
                },
                root,
            )
        assertFalse(
            failing.save(
                "a",
                "contact",
                "Changed",
                "Changed",
                ContactPictureChange.Replace(contactPicturePng(Color.BLUE)),
            ) { true },
        )
        assertEquals(ref, store.reference("a", "contact"))
        assertEquals("Saved name", ContactNicknamePreferences.readNickname(preferences, "a", "contact"))
        assertEquals("Saved note", ContactNotesPreferences.readNotes(preferences, "a", "contact"))
        assertEquals(1, root.walkTopDown().count(File::isFile))
        assertFalse(failing.clearAccount("a"))
        assertEquals(ref, store.reference("a", "contact"))
    }

    /** A Save already past admission must finish before teardown removes nickname, notes and picture together. */
    @Test fun cleanupWaitsForAnAdmittedSaveAndRemovesAllThreeFields() {
        // Resolve Robolectric's instrumented helper before worker scheduling enters the timed section.
        clearContactPrivateDetails(preferences, "unused", store)
        val ready = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val checks =
            java.util.concurrent.atomic
                .AtomicInteger()
        val executor =
            java.util.concurrent.Executors
                .newFixedThreadPool(2)
        try {
            val save =
                executor.submit<Boolean> {
                    store.save(
                        "a",
                        "contact",
                        "Late name",
                        "Late note",
                        ContactPictureChange.Replace(contactPicturePng(Color.RED)),
                    ) {
                        if (checks.incrementAndGet() == 2) {
                            ready.countDown()
                            check(release.await(30, java.util.concurrent.TimeUnit.SECONDS))
                        }
                        true
                    }
                }
            assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val cleanupStarted = java.util.concurrent.CountDownLatch(1)
            val cleanupThread =
                java.util.concurrent.atomic
                    .AtomicReference<Thread>()
            val cleanup =
                executor.submit<Boolean> {
                    cleanupThread.set(Thread.currentThread())
                    cleanupStarted.countDown()
                    clearContactPrivateDetails(preferences, "a", store)
                }
            assertTrue(cleanupStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val deadline =
                System.nanoTime() +
                    java.util.concurrent.TimeUnit.SECONDS
                        .toNanos(5)
            while (cleanupThread.get().state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield()
            assertEquals(Thread.State.BLOCKED, cleanupThread.get().state)
            release.countDown()
            assertTrue(save.get(5, java.util.concurrent.TimeUnit.SECONDS))
            cleanup.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertNull(store.reference("a", "contact"))
            assertNull(ContactNicknamePreferences.readNickname(preferences, "a", "contact"))
            assertNull(ContactNotesPreferences.readNotes(preferences, "a", "contact"))
            assertEquals(0, root.walkTopDown().count(File::isFile))
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    /** Readers resolve while a Save still prepares its bytes, because only the record commit holds the lock. */
    @Test fun readersDoNotWaitForAWriterPreparingItsFile() {
        save("a", "contact", Color.RED)
        val old = checkNotNull(store.reference("a", "contact"))
        val preparing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val lockHeldAtChecks = mutableListOf<Boolean>()
        val replacement = ContactPictureChange.Replace(contactPicturePng(Color.BLUE))
        val writer =
            thread {
                store.save("a", "contact", "Renamed", "Note", replacement) {
                    lockHeldAtChecks += Thread.holdsLock(ContactPictureStore.lock)
                    if (lockHeldAtChecks.size == 1) {
                        preparing.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                    true
                }
            }
        assertTrue(preparing.await(5, TimeUnit.SECONDS))
        val readerDone = CountDownLatch(1)
        var seen: ContactPictureReference? = null
        thread {
            seen = store.reference("a", "contact")
            readerDone.countDown()
        }
        assertTrue("a reader must not wait for the writer", readerDone.await(2, TimeUnit.SECONDS))
        assertEquals(old, seen)
        release.countDown()
        writer.join(5_000)
        assertEquals(listOf(false, true), lockHeldAtChecks)
        assertNotEquals(old, store.reference("a", "contact"))
        assertEquals(1, root.walkTopDown().count(File::isFile))
    }

    /** A reader never waits on a commit in flight, and sees its cleared picture and name only once it succeeds. */
    @Test fun readersSkipABlockedCommitAndSeeItOnlyAfterItSucceeds() {
        val (old, during, after) = readAroundBlockedClear(succeeds = true)
        assertEquals(PictureReads(old, old, "Saved name"), during)
        assertEquals(PictureReads(null, null, "New name"), after)
    }

    /** A commit that fails after blocking leaves readers on the old picture and name throughout. */
    @Test fun readersKeepTheOldSelectionWhenABlockedCommitFails() {
        val (old, during, after) = readAroundBlockedClear(succeeds = false)
        assertEquals(PictureReads(old, old, "Saved name"), during)
        assertEquals(PictureReads(old, old, "Saved name"), after)
    }

    /**
     * Saves a picture, then clears it through a commit that waits after Android's memory-first write. Returns the
     * old reference and what one store reads while that commit waits and after it reports [succeeds].
     */
    private fun readAroundBlockedClear(succeeds: Boolean): Triple<ContactPictureReference, PictureReads, PictureReads> {
        save("a", "contact", Color.RED)
        val old = checkNotNull(store.reference("a", "contact"))
        val gate = GatedPreferenceCommits(preferences)
        val gated = ContactPictureStore(gate.preferences, root)
        val read = {
            PictureReads(gated.current(old), gated.reference("a", "contact"), gated.records.nickname("a", "contact"))
        }
        val writer = thread { gated.save("a", "contact", "New name", "New note", ContactPictureChange.Clear) { true } }
        try {
            assertTrue(gate.entered.await(5, TimeUnit.SECONDS))
            val during = readWithoutWaiting(read)
            gate.finish(succeeds)
            writer.join(5_000)
            return Triple(old, during, read())
        } finally {
            gate.finish(succeeds)
            writer.join(5_000)
        }
    }

    /** What composition resolves for a captured handle, for the account/contact pair and for its nickname. */
    private data class PictureReads(
        val current: ContactPictureReference?,
        val reference: ContactPictureReference?,
        val nickname: String?,
    )

    /** The first composition read after startup does not wait behind the orphan walk, which holds the lock. */
    @Test fun aFirstReadDoesNotWaitBehindTheStartupOrphanWalk() {
        save("a", "contact", Color.RED)
        val walking = CountDownLatch(1)
        val release = CountDownLatch(1)
        val walked =
            object : SharedPreferences by preferences {
                /** Holds the walk's record read, made under the lock, until the test releases it. */
                override fun getString(
                    key: String?,
                    defValue: String?,
                ): String? {
                    if (Thread.currentThread().stackTrace.any { it.methodName == "unreferencedLocked" }) {
                        walking.countDown()
                        check(release.await(5, TimeUnit.SECONDS)) { "the held walk was never released" }
                    }
                    return preferences.getString(key, defValue)
                }
            }
        val cleaning = ContactPictureStore(walked, root)
        val cleanup = thread { cleaning.cleanOrphans() }
        try {
            assertTrue("the walk holds the lock", walking.await(5, TimeUnit.SECONDS))
            assertEquals("Saved name", readWithoutWaiting { cleaning.records.nickname("a", "contact") })
        } finally {
            release.countDown()
            cleanup.join(5_000)
        }
    }

    /** A failing durable commit during teardown is reported, not thrown, so sign-out and wipe keep running. */
    @Test fun failedCommitDuringTeardownDoesNotThrow() {
        save("a", "contact", Color.RED)
        val ref = checkNotNull(store.reference("a", "contact"))
        val failing =
            ContactPictureStore(
                object : SharedPreferences by preferences {
                    /** Hands out an editor whose commits always report failure. */
                    override fun edit(): SharedPreferences.Editor = FailedEditor(preferences.edit())
                },
                root,
            )
        assertTrue(clearContactPrivateDetails(preferences, "a", failing))
        assertNull(ContactNicknamePreferences.readNickname(preferences, "a", "contact"))
        assertEquals(ref, store.reference("a", "contact"))
        assertTrue(File(File(root, ref.owner), ref.fileName).exists())
    }

    /** Stores a solid-colour picture plus name and note for one account/contact pair, asserting success. */
    private fun save(
        account: String,
        contact: String,
        color: Int,
    ) {
        assertTrue(
            store.save(
                account,
                contact,
                "Saved name",
                "Saved note",
                ContactPictureChange.Replace(contactPicturePng(color)),
            ) { true },
        )
    }

    private class FailedEditor(
        private val delegate: SharedPreferences.Editor,
    ) : SharedPreferences.Editor by delegate {
        /** Forwards the write to the delegate while keeping this failing editor in the chain. */
        override fun putString(
            key: String?,
            value: String?,
        ): SharedPreferences.Editor {
            delegate.putString(key, value)
            return this
        }

        /** Forwards the removal to the delegate while keeping this failing editor in the chain. */
        override fun remove(key: String?): SharedPreferences.Editor {
            delegate.remove(key)
            return this
        }

        /** Commits through the delegate but reports the commit as failed. */
        override fun commit(): Boolean {
            delegate.commit()
            return false
        }
    }
}

/** Small deterministic normalized pixels shared by store, loader and UI regression fixtures. */
internal fun contactPicturePng(color: Int): ByteArray {
    val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    return ByteArrayOutputStream().use { output ->
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        bitmap.recycle()
        output.toByteArray()
    }
}
