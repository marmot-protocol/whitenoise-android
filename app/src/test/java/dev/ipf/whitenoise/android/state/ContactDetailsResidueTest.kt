package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Color
import dev.ipf.marmotkit.AccountSummaryFfi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Account-list reconciliation finishes the removal of a departed account's contact nicknames, notes and pictures
 * that an interrupted or failed Sign Out & Wipe left behind, and keeps those of every account still listed (#6407).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ContactDetailsResidueTest {
    private val application: Application = RuntimeEnvironment.getApplication()
    private var failDetailCommits = false
    private val context: Context =
        object : ContextWrapper(application) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(
                name: String,
                mode: Int,
            ): SharedPreferences {
                val delegate = super.getSharedPreferences(name, mode)
                if (name != ContactDetailsSecureStore.SECURE_PREFERENCES_NAME) return delegate
                return failableCommits(delegate)
            }
        }

    /** Installs a deterministic AES test key provider for encrypted contact stores. */
    @Before
    fun installKeys() {
        val provider =
            object : SecureStoreKeyProvider {
                override fun secretKey(): SecretKey = SecretKeySpec(ByteArray(32) { 7 }, "AES")
            }
        ContactDetailsSecureStore.installKeyProvider(provider)
        ContactPictureStore.installKeyProvider(provider)
    }

    /** Clears the test key provider after each test. */
    @After
    fun restoreKeys() {
        ContactDetailsSecureStore.installKeyProvider(null)
        ContactPictureStore.installKeyProvider(null)
    }

    /** The wipe stopped before its contact cleanup; the next account list omits the wiped account. */
    @Test
    fun reconciliationRemovesAbsentAccountsAndKeepsSignedOutOnes() =
        runBlocking {
            val state = appState()
            seed(state, LEAVING)
            seed(state, STAYING)
            val leavingPictures = pictureDirectory(state, LEAVING)
            val stayingPictures = pictureDirectory(state, STAYING)

            reconcile(state, listOf(account(STAYING, signedOut = true)))
            awaitRemoval(leavingPictures)

            assertRemoved(state, LEAVING)
            assertKept(state, STAYING)
            assertEquals(1, stayingPictures.listFiles().orEmpty().size)
        }

    /** The wipe's own save failed, as did the first retry; a later run removes every record and picture file. */
    @Test
    fun failedSavesAreReportedAndALaterRunRemovesRecordsAndPictures() =
        runBlocking {
            val state = appState()
            seed(state, LEAVING)
            seed(state, STAYING)
            val leavingPictures = pictureDirectory(state, LEAVING)
            val pictures = state.contactPictureStore
            val listed = listOf(account(STAYING))

            failDetailCommits = true
            clearContactPrivateDetails(pictures.detailsStore, LEAVING, pictures)
            assertEquals(1, failedStores(state, listed))
            assertKept(state, LEAVING)
            assertTrue(leavingPictures.exists())

            failDetailCommits = false
            assertEquals(0, failedStores(state, listed))
            assertRemoved(state, LEAVING)
            assertFalse(leavingPictures.exists())
            assertKept(state, STAYING)
        }

    /** Records can already be gone while their encrypted files remain, when the process died between the two. */
    @Test
    fun reconciliationRemovesPictureFilesWhoseRecordsAreAlreadyGone() =
        runBlocking {
            val state = appState()
            seed(state, LEAVING)
            val leavingPictures = pictureDirectory(state, LEAVING)
            val pictures = state.contactPictureStore
            assertTrue(synchronized(ContactPictureStore.lock) { pictures.revokeAccountLocked(LEAVING) })

            reconcile(state, listOf(account(STAYING)))
            awaitRemoval(leavingPictures)

            assertRemoved(state, LEAVING)
        }

    /** A picture directory that survives deletion fails the pass, so the next account list removes it. */
    @Test
    fun undeletedPictureFilesFailThePassAndALaterRunRemovesThem() {
        val state = appState()
        seed(state, LEAVING)
        val leavingPictures = pictureDirectory(state, LEAVING)
        val absent = AccountResidueMatch.absentFrom(listOf(account(STAYING)))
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
        seed(state, LEAVING)
        val leavingPictures = pictureDirectory(state, LEAVING)

        state.contactPictureStore.removeAccounts(AccountResidueMatch.absentFrom(emptyList())) { false }

        assertKept(state, LEAVING)
        assertTrue(leavingPictures.exists())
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
    private fun failedStores(
        state: WhiteNoiseAppState,
        accounts: List<AccountSummaryFfi>,
    ): Int {
        val absent = AccountResidueMatch.absentFrom(accounts)
        return state
            .accountResidueStores()
            .count { store -> !attemptResidueCleanup("test") { store.removeAccounts(absent) } }
    }

    /** Seeds a nickname, note, and encrypted picture file for [account]. */
    private fun seed(
        state: WhiteNoiseAppState,
        account: String,
    ) = assertTrue(
        state.contactPictureStore.save(
            account,
            CONTACT,
            "Nickname $account",
            "Note $account",
            ContactPictureChange.Replace(contactPicturePng(Color.RED)),
        ) { true },
    )

    /** Returns the on-disk encrypted picture directory for [account]. */
    private fun pictureDirectory(
        state: WhiteNoiseAppState,
        account: String,
    ): File {
        val reference = checkNotNull(state.contactPictureStore.reference(account, CONTACT))
        val directory = File(application.noBackupFilesDir, "contact-pictures/${reference.owner}")
        assertTrue(directory.isDirectory)
        return directory
    }

    /** Asserts that [account]'s nickname, note, and picture reference remain stored. */
    private fun assertKept(
        state: WhiteNoiseAppState,
        account: String,
    ) {
        val store = state.contactPictureStore.detailsStore
        assertEquals("Nickname $account", ContactNicknamePreferences.readNickname(store, account, CONTACT))
        assertEquals("Note $account", ContactNotesPreferences.readNotes(store, account, CONTACT))
        assertNotNull(state.contactPictureStore.reference(account, CONTACT))
    }

    /** Asserts that [account]'s nickname, note, and picture reference are absent. */
    private fun assertRemoved(
        state: WhiteNoiseAppState,
        account: String,
    ) {
        val store = state.contactPictureStore.detailsStore
        assertNull(ContactNicknamePreferences.readNickname(store, account, CONTACT))
        assertNull(ContactNotesPreferences.readNotes(store, account, CONTACT))
        assertNull(state.contactPictureStore.reference(account, CONTACT))
    }

    /** Builds a [WhiteNoiseAppState] backed by the failable-commit test context. */
    private fun appState() =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = listOf(account(LEAVING), account(STAYING)),
            activeAccountRef = STAYING,
        )

    /** Creates a synthetic account summary for [label]. */
    private fun account(
        label: String,
        signedOut: Boolean = false,
    ) = StateRecords.accountSummary(
        label = label,
        accountIdHex = if (label == LEAVING) "a1".repeat(32) else "b2".repeat(32),
        signedOut = signedOut,
        running = !signedOut,
    )

    /** Fails commits without writing while [failDetailCommits] is set. */
    private fun failableCommits(delegate: SharedPreferences): SharedPreferences =
        object : SharedPreferences by delegate {
            override fun edit(): SharedPreferences.Editor {
                val editor = delegate.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun commit(): Boolean = !failDetailCommits && editor.commit()
                }
            }
        }

    private companion object {
        const val LEAVING = "account-a"
        const val STAYING = "account-a2"
        val CONTACT = "ab".repeat(32)
    }
}
