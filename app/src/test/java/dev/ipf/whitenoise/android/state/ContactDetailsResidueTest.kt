package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Looper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.LocalCleanupReportFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.WipeOutcomeFfi
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.lang.reflect.Proxy
import java.time.Duration
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

/**
 * Account-list reconciliation finishes the removal of a departed account's contact nicknames, notes and pictures
 * that an interrupted or failed Sign Out & Wipe left behind, and keeps those of every account still listed (#6407).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ContactDetailsResidueTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private var wiped = false
    private val application: Application = RuntimeEnvironment.getApplication()
    private var failDetailCommits = false
    private val context: Context =
        object : ContextWrapper(application) {
            /** Returns this wrapper so store helpers see the failable preferences override. */
            override fun getApplicationContext(): Context = this

            /** Wraps the encrypted contact-details preferences so tests can inject commit failures. */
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
                /** Supplies a fixed 256-bit AES key for deterministic Robolectric store tests. */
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

    /**
     * The wipe's contact commits failed and the process restarted. Signing the same key in again, before any account
     * list omitted it, keeps the session closed until the journal has removed every record and picture file.
     */
    @Test
    fun aFailedWipeCleanupFinishesBeforeTheSameKeyOpensASession() =
        runMainLooperTest {
            val wiping = appState(active = LEAVING)
            seed(wiping, LEAVING)
            seed(wiping, STAYING)
            val leavingPictures = pictureDirectory(wiping, LEAVING)

            failDetailCommits = true
            val completion = checkNotNull(wiping.signOutAndWipeActiveAccount())
            assertFalse("a failed contact commit must not produce a clean wipe", completion.report.clean)
            assertEquals(true, wiping.accountWipeCleanupJournal().pendingFor(LEAVING)?.contactPending)

            // The same key is imported again, so the restarted app's account list has its label once more.
            wiped = false
            val restarted = appState(active = STAYING)
            reconcile(restarted, listOf(account(LEAVING), account(STAYING)))
            restarted.setActiveAccount(LEAVING)

            assertEquals(STAYING, restarted.activeAccountRef)
            assertEquals(true, restarted.accountWipeCleanupJournal().pendingFor(LEAVING)?.contactPending)
            assertKept(restarted, LEAVING)
            assertTrue(leavingPictures.exists())

            failDetailCommits = false
            restarted.setActiveAccount(LEAVING)

            assertEquals(LEAVING, restarted.activeAccountRef)
            assertRemoved(restarted, LEAVING)
            assertFalse(leavingPictures.exists())
            assertNull(restarted.accountWipeCleanupJournal().pendingFor(LEAVING))
            assertKept(restarted, STAYING)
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

    /**
     * The process stopped after native removal committed but before the journal recorded it. With no account-list
     * retry run, importing the same key settles that wipe before the engine can restore the label.
     */
    @Test
    fun importingTheSameKeySettlesAnInterruptedWipeFirst() =
        runMainLooperTest {
            val wiping = appState(active = LEAVING)
            seed(wiping, LEAVING)
            seed(wiping, STAYING)
            val leavingPictures = pictureDirectory(wiping, LEAVING)
            recordUnconfirmedWipe(wiping)
            wiped = true

            val (restarted, detailsAtImport, picturesAtImport) = importAfterWipe(leavingPictures)

            assertNull(detailsAtImport)
            assertFalse(picturesAtImport)
            assertRemoved(restarted, LEAVING)
            assertKept(restarted, STAYING)
        }

    /**
     * Leftover contact details from a wipe whose journal already finished (or predates contactPending) are still
     * removed before same-key import can restore the label, while a listed account keeps its details.
     */
    @Test
    fun importingTheSameKeyClearsContactDetailsWithoutAPendingJournal() =
        runMainLooperTest {
            val wiping = appState(active = LEAVING)
            seed(wiping, LEAVING)
            seed(wiping, STAYING)
            val leavingPictures = pictureDirectory(wiping, LEAVING)
            wiped = true

            val (restarted, detailsAtImport, picturesAtImport) = importAfterWipe(leavingPictures)

            assertNull(detailsAtImport)
            assertFalse(picturesAtImport)
            assertRemoved(restarted, LEAVING)
            assertKept(restarted, STAYING)
        }

    /** Runs a same-key import and reports what contact details and picture directory existed when login ran. */
    private suspend fun importAfterWipe(leavingPictures: File): Triple<WhiteNoiseAppState, String?, Boolean> {
        var detailsAtImport: String? = "login not reached"
        var picturesAtImport = true
        lateinit var restarted: WhiteNoiseAppState
        val engine =
            object : IdentityLoginCalls by RecordingIdentityLoginCalls(loginFails = { error("unused") }) {
                override suspend fun login(
                    nsec: String,
                    relays: List<String>,
                    keyPackageRelays: List<String>,
                    selectedRelaysOnly: Boolean,
                ): AccountSummaryFfi {
                    val store = restarted.contactPictureStore.detailsStore
                    detailsAtImport = ContactNicknamePreferences.readNickname(store, LEAVING, CONTACT)
                    picturesAtImport = leavingPictures.exists()
                    wiped = false
                    return account(LEAVING)
                }
            }
        restarted = appState(active = STAYING, identityLoginCalls = engine)
        restarted.identityImport.importIdentity("nsec1" + "q".repeat(58))
        return Triple(restarted, detailsAtImport, picturesAtImport)
    }

    /** A damaged journal written before native removal proves nothing, so a still-listed account keeps everything. */
    @Test
    fun anUnreadableJournalKeepsAListedAccountsContactDetails() =
        runMainLooperTest {
            val wiping = appState(active = LEAVING)
            seed(wiping, LEAVING)
            val leavingPictures = pictureDirectory(wiping, LEAVING)
            recordUnconfirmedWipe(wiping)
            File(application.noBackupFilesDir, "account-wipe-cleanup/${accountWipeJournalFileName(LEAVING)}")
                .writeText("{")

            val restarted = appState(active = STAYING)
            restarted.settleInterruptedWipes()
            restarted.setActiveAccount(LEAVING)

            assertEquals(LEAVING, restarted.activeAccountRef)
            assertKept(restarted, LEAVING)
            assertEquals(1, leavingPictures.listFiles().orEmpty().size)
        }

    /** A newer account list arriving mid-pass stops it, both before the records commit and before files are deleted. */
    @Test
    fun aListReplacedDuringThePassKeepsRecordsAndPictures() {
        val state = appState()
        seed(state, LEAVING)
        val leavingPictures = pictureDirectory(state, LEAVING)
        val absent = AccountResidueMatch.absentFrom(listOf(account(STAYING)))

        removeWhileReplacingTheList(state, absent, replaceAfterChecks = 1)
        assertKept(state, LEAVING)
        assertEquals(1, leavingPictures.listFiles().orEmpty().size)

        removeWhileReplacingTheList(state, absent, replaceAfterChecks = 2)
        assertRemoved(state, LEAVING)
        assertEquals(1, leavingPictures.listFiles().orEmpty().size)
    }

    /**
     * The legacy plaintext deletion reaches memory but not disk. The removal keeps failing until it is durable, and a
     * restarted process that reads the surviving values from disk removes them.
     */
    @Test
    fun anUnwrittenLegacyDeletionKeepsTheRemovalPendingAcrossARestart() {
        val delegate = application.getSharedPreferences("legacy-contact-fault", Context.MODE_PRIVATE)
        val nickname = checkNotNull(ContactNicknamePreferences.preferenceKey(LEAVING, CONTACT))
        val note = checkNotNull(ContactNotesPreferences.preferenceKey(LEAVING, CONTACT))
        assertTrue(
            delegate
                .edit()
                .clear()
                .putString(nickname, "Old nickname")
                .putString(note, "Old note")
                .commit(),
        )
        val disk = DiskFaultPreferences(delegate, legacyKeys = setOf(nickname, note))
        val departing = AccountResidueMatch.departing(LEAVING, null)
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
        assertNull(ContactNicknamePreferences.readNickname(restarted.detailsStore, LEAVING, CONTACT))
        assertNull(ContactNotesPreferences.readNotes(restarted.detailsStore, LEAVING, CONTACT))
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

    /** Writes the record a wipe commits before native removal, leaving removal unconfirmed. */
    private fun recordUnconfirmedWipe(state: WhiteNoiseAppState) {
        val record = buildPreparedAccountWipeCleanup(null, LEAVING, account(LEAVING).accountIdHex, owed = false)
        assertTrue(state.accountWipeCleanupJournal().record(record))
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

    /** Builds a [WhiteNoiseAppState] backed by the failable-commit test context and the fake engine. */
    private fun appState(
        active: String = STAYING,
        identityLoginCalls: IdentityLoginCalls? = null,
    ) = WhiteNoiseAppState(
        context = context,
        draftStore = DraftStore.forContext(context),
        accountIdHexResolver = { null },
        accounts = listOf(account(LEAVING), account(STAYING)),
        activeAccountRef = active,
        identityLoginCalls = identityLoginCalls,
    ).also { state ->
        WhiteNoiseAppState::class.java
            .getDeclaredField("marmotRuntime")
            .apply { isAccessible = true }
            .set(state, AppMarmotRuntime(rootPath = "test", marmot = marmot))
    }

    /** The engine calls a wipe of [LEAVING] and a later activation make; [wiped] drops it from the account list. */
    @Suppress("UNCHECKED_CAST")
    private val marmot =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            when (method.name) {
                "signOutAndWipe" -> {
                    wiped = true
                    WipeOutcomeFfi(
                        groupsLeft = 0u,
                        groupLeaveFailures = emptyList(),
                        keyPackagesDeleted = 1u,
                        keyPackageFailures = emptyList(),
                        localCleanup = LocalCleanupReportFfi(completed = true, reason = null),
                        groupsLeftToSiblings = 0u,
                        siblingsNotReached = false,
                    )
                }
                "listAccounts" ->
                    if (wiped) listOf(account(STAYING)) else listOf(account(LEAVING), account(STAYING))
                "signInAccount" -> Unit
                "onboardingRecoveryRequired" -> false
                "onboardingSnapshot" -> null
                "attachmentDownloadPolicy" -> AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
                "accountUnreadSummary", "chatList" -> emptyList<Any>()
                "toString" -> "ContactDetailsResidueMarmotFake"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments?.firstOrNull()
                else -> {
                    val failure = UnsupportedOperationException("Unexpected Marmot call: ${method.name}")
                    val continuation = arguments?.lastOrNull() as? Continuation<Any?> ?: throw failure
                    continuation.resumeWithException(failure)
                    COROUTINE_SUSPENDED
                }
            }
        } as MarmotInterface

    /** Runs [block] while pumping the main looper, which the wipe and activation dispatch to. */
    private fun runMainLooperTest(block: suspend CoroutineScope.() -> Unit) =
        runBlocking {
            val test = async(block = block)
            withTimeout(30_000) {
                while (!test.isCompleted) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
                    delay(1)
                }
                test.await()
            }
        }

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

    private companion object {
        const val LEAVING = "account-a"
        const val STAYING = "account-a2"
        val CONTACT = "ab".repeat(32)
    }
}
