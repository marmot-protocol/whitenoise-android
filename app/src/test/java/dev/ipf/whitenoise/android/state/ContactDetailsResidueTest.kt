package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.marmotkit.AccountSummaryFfi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Account-list reconciliation finishes the removal of a departed account's contact nicknames, notes and pictures
 * that an interrupted or failed Sign Out & Wipe left behind, and keeps those of every account still listed (#6407).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
internal class ContactDetailsResidueTest : ContactDetailsResidueFixture() {
    /** The wipe stopped before its contact cleanup; the next account list omits the wiped account. */
    @Test
    fun reconciliationRemovesAbsentAccountsAndKeepsSignedOutOnes() =
        runBlocking {
            val state = appState()
            seed(state, leaving)
            seed(state, staying)
            val leavingPictures = pictureDirectory(state, leaving)
            val stayingPictures = pictureDirectory(state, staying)

            reconcile(state, listOf(account(staying, signedOut = true)))
            awaitRemoval(leavingPictures)

            assertRemoved(state, leaving)
            assertKept(state, staying)
            assertEquals(1, stayingPictures.listFiles().orEmpty().size)
        }

    /** The wipe's own save failed, as did the first retry; a later run removes every record and picture file. */
    @Test
    fun failedSavesAreReportedAndALaterRunRemovesRecordsAndPictures() =
        runBlocking {
            val state = appState()
            seed(state, leaving)
            seed(state, staying)
            val leavingPictures = pictureDirectory(state, leaving)
            val pictures = state.contactPictureStore
            val listed = listOf(account(staying))

            failDetailCommits = true
            clearContactPrivateDetails(pictures.detailsStore, leaving, pictures)
            assertEquals(1, failedStores(state, listed))
            assertKept(state, leaving)
            assertTrue(leavingPictures.exists())

            failDetailCommits = false
            assertEquals(0, failedStores(state, listed))
            assertRemoved(state, leaving)
            assertFalse(leavingPictures.exists())
            assertKept(state, staying)
        }

    /**
     * The wipe's contact commits failed and the process restarted. Signing the same key in again, before any account
     * list omitted it, keeps the session closed until the journal has removed every record and picture file.
     */
    @Test
    fun aFailedWipeCleanupFinishesBeforeTheSameKeyOpensASession() =
        runMainLooperTest {
            val wiping = appState(active = leaving)
            seed(wiping, leaving)
            seed(wiping, staying)
            val leavingPictures = pictureDirectory(wiping, leaving)

            failDetailCommits = true
            val completion = checkNotNull(wiping.signOutAndWipeActiveAccount())
            assertFalse("a failed contact commit must not produce a clean wipe", completion.report.clean)
            assertEquals(true, wiping.accountWipeCleanupJournal().pendingFor(leaving)?.contactPending)

            // The same key is imported again, so the restarted app's account list has its label once more.
            wiped = false
            val restarted = appState(active = staying)
            reconcile(restarted, listOf(account(leaving), account(staying)))
            restarted.setActiveAccount(leaving)

            assertEquals(staying, restarted.activeAccountRef)
            assertEquals(true, restarted.accountWipeCleanupJournal().pendingFor(leaving)?.contactPending)
            assertKept(restarted, leaving)
            assertTrue(leavingPictures.exists())

            failDetailCommits = false
            restarted.setActiveAccount(leaving)

            assertEquals(leaving, restarted.activeAccountRef)
            assertRemoved(restarted, leaving)
            assertFalse(leavingPictures.exists())
            assertNull(restarted.accountWipeCleanupJournal().pendingFor(leaving))
            assertKept(restarted, staying)
        }

    /** Records can already be gone while their encrypted files remain, when the process died between the two. */
    @Test
    fun reconciliationRemovesPictureFilesWhoseRecordsAreAlreadyGone() =
        runBlocking {
            val state = appState()
            seed(state, leaving)
            val leavingPictures = pictureDirectory(state, leaving)
            val pictures = state.contactPictureStore
            assertTrue(synchronized(ContactPictureStore.lock) { pictures.revokeAccountLocked(leaving) })

            reconcile(state, listOf(account(staying)))
            awaitRemoval(leavingPictures)

            assertRemoved(state, leaving)
        }

    /** A picture directory that survives deletion fails the pass, so the next account list removes it. */
    @Test
    fun undeletedPictureFilesFailThePassAndALaterRunRemovesThem() {
        val state = appState()
        seed(state, leaving)
        val leavingPictures = pictureDirectory(state, leaving)
        val absent = AccountResidueMatch.absentFrom(listOf(account(staying)))
        val stuck =
            ContactPictureStore(
                state.contactPictureStore.detailsStore,
                File(application.noBackupFilesDir, "contact-pictures"),
                deleteDirectory = { false },
            )

        assertThrows(IllegalStateException::class.java) { stuck.removeAccounts(absent) }
        assertTrue(leavingPictures.exists())

        state.contactPictureStore.removeAccounts(absent)
        assertFalse(leavingPictures.exists())
    }

    /** An account list that has since been replaced removes nothing. */
    @Test
    fun aStaleAccountListRemovesNothing() {
        val state = appState()
        seed(state, leaving)
        val leavingPictures = pictureDirectory(state, leaving)

        state.contactPictureStore.removeAccounts(AccountResidueMatch.absentFrom(emptyList())) { false }

        assertKept(state, leaving)
        assertTrue(leavingPictures.exists())
    }

    /** A newer account list arriving mid-pass stops it, both before the records commit and before files are deleted. */
    @Test
    fun aListReplacedDuringThePassKeepsRecordsAndPictures() {
        val state = appState()
        seed(state, leaving)
        val leavingPictures = pictureDirectory(state, leaving)
        val absent = AccountResidueMatch.absentFrom(listOf(account(staying)))

        removeWhileReplacingTheList(state, absent, replaceAfterChecks = 1)
        assertKept(state, leaving)
        assertEquals(1, leavingPictures.listFiles().orEmpty().size)

        removeWhileReplacingTheList(state, absent, replaceAfterChecks = 2)
        assertRemoved(state, leaving)
        assertEquals(1, leavingPictures.listFiles().orEmpty().size)
    }

    /**
     * The legacy plaintext deletion reaches memory but not disk. The removal keeps failing until it is durable, and a
     * restarted process that reads the surviving values from disk removes them.
     */
    @Test
    fun anUnwrittenLegacyDeletionKeepsTheRemovalPendingAcrossARestart() {
        val delegate = application.getSharedPreferences("legacy-contact-fault", Context.MODE_PRIVATE)
        val nickname = checkNotNull(ContactNicknamePreferences.preferenceKey(leaving, privateContact))
        val note = checkNotNull(ContactNotesPreferences.preferenceKey(leaving, privateContact))
        assertTrue(
            delegate
                .edit()
                .clear()
                .putString(nickname, "Old nickname")
                .putString(note, "Old note")
                .commit(),
        )
        val disk = DiskFaultPreferences(delegate, legacyKeys = setOf(nickname, note))
        val departing = AccountResidueMatch.departing(leaving, null)
        val root = File(application.noBackupFilesDir, "contact-pictures")

        disk.failLegacyRemoval = true
        val first = ContactPictureStore(disk, root)
        assertThrows(IllegalStateException::class.java) { first.removeAccounts(departing) }
        assertFalse(delegate.contains(nickname))
        assertThrows(IllegalStateException::class.java) { first.removeAccounts(departing) }

        disk.restart()
        assertTrue(delegate.contains(nickname))
        disk.failLegacyRemoval = false
        val restarted = ContactPictureStore(DiskFaultPreferences(delegate, setOf(nickname, note)), root)
        restarted.removeAccounts(departing)

        assertFalse(delegate.contains(nickname))
        assertFalse(delegate.contains(note))
        assertNull(ContactNicknamePreferences.readNickname(restarted.detailsStore, leaving, privateContact))
        assertNull(ContactNotesPreferences.readNotes(restarted.detailsStore, leaving, privateContact))
    }

    /** Runs one removal pass whose account list is replaced right after its [replaceAfterChecks]th check. */
    private fun removeWhileReplacingTheList(
        state: WhiteNoiseAppState,
        match: AccountResidueMatch,
        replaceAfterChecks: Int,
    ) {
        val token = state.accountListLifetime.advance()
        var checks = 0
        state.contactPictureStore.removeAccounts(match) {
            val current = state.accountListLifetime.isCurrent(token)
            if (++checks == replaceAfterChecks) state.accountListLifetime.advance()
            current
        }
    }

    /** Triggers account-list residue reconciliation for [accounts]. */
    private fun reconcile(
        state: WhiteNoiseAppState,
        accounts: List<AccountSummaryFfi>,
    ) = state.scheduleAccountResidueReconciliation(accounts, state.accountListLifetime.advance())

    /** Waits until [directory] is deleted on disk. */
    private suspend fun awaitRemoval(directory: File) =
        withTimeout(5_000) {
            while (directory.exists()) delay(10)
        }

    /** How many registry stores failed one retention pass, which is what makes a later account list retry them. */
    private suspend fun failedStores(
        state: WhiteNoiseAppState,
        accounts: List<AccountSummaryFfi>,
    ): Int {
        val absent = AccountResidueMatch.absentFrom(accounts)
        val failed =
            state
                .accountResidueStores()
                .count { store -> !attemptResidueCleanup("test") { store.removeAccounts(absent) } }
        return failed + if (state.attemptContactResidueReconciliation(accounts) { true }) 0 else 1
    }

    /** Preferences whose legacy removal can update memory without reaching the simulated disk. */
    private class DiskFaultPreferences(
        private val delegate: SharedPreferences,
        private val legacyKeys: Set<String>,
    ) : SharedPreferences by delegate {
        var failLegacyRemoval = false
        private var disk: Map<String, Any?> = delegate.all.toMap()

        override fun edit(): SharedPreferences.Editor {
            val editor = delegate.edit()
            return object : SharedPreferences.Editor by editor {
                private var removesLegacy = false

                override fun remove(key: String): SharedPreferences.Editor {
                    removesLegacy = removesLegacy || key in legacyKeys
                    editor.remove(key)
                    return this
                }

                override fun putString(
                    key: String,
                    value: String?,
                ): SharedPreferences.Editor {
                    editor.putString(key, value)
                    return this
                }

                override fun commit(): Boolean {
                    check(editor.commit())
                    if (failLegacyRemoval && removesLegacy) return false
                    disk = delegate.all.toMap()
                    return true
                }
            }
        }

        /** Replaces memory with what reached disk, as a new process would load it. */
        fun restart() {
            val edit = delegate.edit().clear()
            disk.forEach { (key, value) -> edit.putString(key, value as String) }
            check(edit.commit())
        }
    }
}
