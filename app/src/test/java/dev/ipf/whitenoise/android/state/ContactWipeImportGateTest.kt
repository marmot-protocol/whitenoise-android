package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.amber.AMBER_CERT
import dev.ipf.whitenoise.android.amber.AmberPublicKeyResult
import dev.ipf.whitenoise.android.amber.Nip55
import dev.ipf.whitenoise.android.amber.installSigner
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
internal class ContactWipeImportGateTest : ContactDetailsResidueFixture() {
    /**
     * The process stopped after native removal committed but before the journal recorded it. With no account-list
     * retry run, importing the same key settles that wipe before the engine can restore the label.
     */
    @Test
    fun importingTheSameKeySettlesAnInterruptedWipeFirst() =
        runMainLooperTest {
            val wiping = appState(active = leaving)
            seed(wiping, leaving)
            seed(wiping, staying)
            val leavingPictures = pictureDirectory(wiping, leaving)
            recordUnconfirmedWipe(wiping)
            wiped = true

            val (restarted, detailsAtImport, picturesAtImport) = importAfterWipe(leavingPictures)

            assertNull(detailsAtImport)
            assertFalse(picturesAtImport)
            assertRemoved(restarted, leaving)
            assertKept(restarted, staying)
        }

    /** A same-key login cannot turn an empty-device cleanup obligation into an ordinary account switch. */
    @Test
    fun lastWipeClearsDiagnosticsBeforeLogin() = runMainLooperTest { verifyLastAccountImport(confirmed = false) }

    /** Retry must still clear diagnostics if a process stopped after recording the removal. */
    @Test
    fun confirmedLastWipeFinishesBeforeLogin() = runMainLooperTest { verifyLastAccountImport(confirmed = true) }

    /** Observe the files and journal at the login boundary, before the native account can reappear. */
    private suspend fun verifyLastAccountImport(confirmed: Boolean) {
        onlyAccount = true
        val original = appState(active = leaving)
        seed(original, leaving)
        val pictures = pictureDirectory(original, leaving)
        val diagnostics = File(application.filesDir, "startup_diagnostics/latest.txt")
        diagnostics.parentFile?.mkdirs()
        diagnostics.writeText("previous session")
        recordUnconfirmedWipe(original)
        if (confirmed) original.recordWipedAccountDeviceResidueCleanup(leaving)
        wiped = true
        var cleanAtLogin = false
        val (restarted) =
            importAfterWipe(pictures) {
                cleanAtLogin = !diagnostics.exists() && !original.accountWipeCleanupJournal().hasRecord(leaving)
            }
        assertTrue("diagnostics and journal must be gone before the key is restored", cleanAtLogin)
        assertFalse(wiped)
        assertFalse(pictures.exists())
        assertFalse(restarted.accountWipeCleanupJournal().hasRecord(leaving))
        assertFalse(diagnostics.exists())
    }

    /** A newer inventory invalidates the empty snapshot before it can retire device diagnostics or allow login. */
    @Test
    fun staleEmptyInventoryKeepsTheWipeAndStopsImport() =
        runMainLooperTest {
            onlyAccount = true
            recordUnconfirmedWipe(appState(active = leaving))
            wiped = true
            val diagnostics = File(application.filesDir, "startup_diagnostics/latest.txt")
            diagnostics.parentFile?.mkdirs()
            diagnostics.writeText("newer session")
            val engine = RecordingIdentityLoginCalls(loginFails = { error("unexpected login") })
            val restarted = appState(identityLoginCalls = engine)
            onAccountInventory = { restarted.accountListLifetime.advance { Unit } }
            restarted.identityImport.importIdentity(nsec)
            assertTrue(engine.logins.isEmpty())
            assertTrue(engine.setupBegins.isEmpty())
            assertTrue(diagnostics.isFile)
            assertTrue(restarted.accountWipeCleanupJournal().hasRecord(leaving))
        }

    /**
     * Leftover contact details from a wipe whose journal already finished (or predates contactPending) are still
     * removed before same-key import can restore the label, while a listed account keeps its details.
     */
    @Test
    fun importingTheSameKeyClearsContactDetailsWithoutAPendingJournal() =
        runMainLooperTest {
            val wiping = appState(active = leaving)
            seed(wiping, leaving)
            seed(wiping, staying)
            val leavingPictures = pictureDirectory(wiping, leaving)
            wiped = true

            val (restarted, detailsAtImport, picturesAtImport) = importAfterWipe(leavingPictures)

            assertNull(detailsAtImport)
            assertFalse(picturesAtImport)
            assertRemoved(restarted, leaving)
            assertKept(restarted, staying)
        }

    /** Runs a same-key import and reports what contact details and picture directory existed when login ran. */
    private suspend fun importAfterWipe(
        leavingPictures: File,
        beforeLogin: () -> Unit = {},
    ): Triple<WhiteNoiseAppState, String?, Boolean> {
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
                    detailsAtImport = ContactNicknamePreferences.readNickname(store, leaving, privateContact)
                    picturesAtImport = leavingPictures.exists()
                    beforeLogin()
                    wiped = false
                    return account(leaving)
                }
            }
        restarted = appState(active = staying, identityLoginCalls = engine)
        restarted.identityImport.importIdentity(nsec)
        return Triple(restarted, detailsAtImport, picturesAtImport)
    }

    /** A damaged journal written before native removal proves nothing, so a still-listed account keeps everything. */
    @Test
    fun anUnreadableJournalKeepsAListedAccountsContactDetails() =
        runMainLooperTest {
            val wiping = appState(active = leaving)
            seed(wiping, leaving)
            val leavingPictures = pictureDirectory(wiping, leaving)
            val queued = seedOutgoingMedia(application, leaving)
            corruptWipeJournal(wiping)

            val restarted = appState(active = staying)
            restarted.settleInterruptedWipes()
            restarted.setActiveAccount(leaving)

            assertEquals(leaving, restarted.activeAccountRef)
            assertKept(restarted, leaving)
            assertEquals(1, leavingPictures.listFiles().orEmpty().size)
            assertTrue((queued.journaled + queued.loose).all(File::isFile))
            val collections = AttachmentCollectionJournal(application.noBackupFilesDir)
            assertEquals("op-$leaving", collections.read(leaving, "group").single().id)
        }

    /** A key failure in optional contact details does not stop native sign-in when the wipe journal is empty. */
    @Test
    fun unreadableContactDetailsWithoutAWipeJournalStillReachNativeLogin() =
        runMainLooperTest {
            seed(appState(), staying)
            val keyRead = failContactDetailsKeyReads()
            val engine = RecordingIdentityLoginCalls(loginFails = { MarmotKitException.Runtime("stop after login") })
            val restarted = appState(identityLoginCalls = engine)

            restarted.identityImport.importIdentity(nsec)

            assertTrue(keyRead.get())
            assertEquals(listOf(nsec), engine.logins.map { it.nsec })
        }

    /** An unreadable wipe receipt and unreadable encrypted details block Amber with the cleanup-specific notice. */
    @Test
    fun unreadableWipeAndContactDetailsBlockAmberAndKeepTheCleanupNotice() =
        runMainLooperTest {
            val wiping = appState(active = leaving)
            seed(wiping, leaving)
            corruptWipeJournal(wiping)
            wiped = true
            val keyRead = failContactDetailsKeyReads()
            val restarted = appState()
            val requested = AtomicBoolean()
            restarted.amberPublicKeyRequest = {
                requested.set(true)
                throw MarmotKitException.ExternalSignerRejected()
            }

            restarted.loginWithAmber()

            assertTrue(keyRead.get())
            assertFalse(requested.get())
            assertEquals(AppText.Resource(R.string.wipe_outcome_local_wipe_incomplete), restarted.toast?.detail)
            assertNull(restarted.amberSignInStage)
        }

    /** A failed write must still block same-key import when departed contact details remain readable. */
    @Test
    fun readableDepartedContactDetailsThatCannotBeDeletedStillBlockLogin() =
        runMainLooperTest {
            val wiping = appState(active = leaving)
            seed(wiping, leaving)
            val pictures = pictureDirectory(wiping, leaving)
            wiped = true
            failDetailCommits = true
            val engine = RecordingIdentityLoginCalls(loginFails = { MarmotKitException.Runtime("stop after login") })
            val restarted = appState(identityLoginCalls = engine)

            restarted.identityImport.importIdentity(nsec)

            assertTrue(engine.setupBegins.isEmpty())
            assertTrue(engine.logins.isEmpty())
            assertKept(restarted, leaving)
            assertTrue(pictures.exists())
        }

    /** Stage-based Amber onboarding starts with the wiped key only after its old contact details disappear. */
    @Test
    fun amberSettlesAnInterruptedWipeBeforeNativeOnboarding() =
        runMainLooperTest {
            val wiping = appState(active = leaving)
            seed(wiping, leaving)
            seed(wiping, staying)
            val pictures = pictureDirectory(wiping, leaving)
            recordUnconfirmedWipe(wiping)
            wiped = true
            val restarted = appState()
            val signer = Nip55.AMBER_PACKAGE
            application.installSigner(signer, AMBER_CERT)
            restarted.amberPublicKeyRequest = { AmberPublicKeyResult(account(leaving).accountIdHex, signer) }
            var residueAtBegin: Boolean? = null
            amberOnboardingFailure = {
                residueAtBegin = hasContactResidue(restarted, pictures)
                MarmotKitException.ExternalSignerRejected()
            }

            restarted.loginWithAmber()

            assertEquals(false, residueAtBegin)
            assertKept(restarted, staying)
        }

    /** A selection accepted while wipe settlement is waiting retires the older Amber request. */
    @Test
    fun selectionDuringWipeSettlementDoesNotOpenAmber() =
        runMainLooperTest {
            val state = appState()
            onAccountInventory = { state.accountSession.handoff.beginRequest(leaving) }
            val requested = AtomicBoolean()
            state.amberPublicKeyRequest = {
                requested.set(true)
                throw MarmotKitException.ExternalSignerRejected()
            }

            val result = runCatching { state.loginWithAmber() }

            assertTrue(result.exceptionOrNull() is CancellationException)
            assertFalse(requested.get())
            assertNull(state.amberSignInStage)
        }

    /** The consent-gated native recovery call sees no old contact details for the key it is about to recover. */
    @Test
    fun setupRecoverySettlesAnInterruptedWipeBeforeNativeLogin() =
        runMainLooperTest {
            val wiping = appState(active = leaving)
            seed(wiping, leaving)
            seed(wiping, staying)
            val pictures = pictureDirectory(wiping, leaving)
            recordUnconfirmedWipe(wiping)
            wiped = true
            lateinit var restarted: WhiteNoiseAppState
            var residueAtRecovery: Boolean? = null
            val engine =
                RecordingIdentityLoginCalls(
                    loginFails = { MarmotKitException.Runtime("unexpected legacy login") },
                    recoveryFails = {
                        residueAtRecovery = hasContactResidue(restarted, pictures)
                        MarmotKitException.Runtime("stop after login")
                    },
                )
            restarted = appState(identityLoginCalls = engine)

            restarted.identityImport.recoverIncompleteIdentitySetup(nsec)

            assertEquals(false, residueAtRecovery)
            assertEquals(nsec, engine.recoveries.single().nsec)
            assertKept(restarted, staying)
        }

    private fun hasContactResidue(
        state: WhiteNoiseAppState,
        pictures: File,
    ): Boolean {
        val store = state.contactPictureStore.detailsStore
        return ContactNicknamePreferences.readNickname(store, leaving, privateContact) != null ||
            ContactNotesPreferences.readNotes(store, leaving, privateContact) != null ||
            pictures.exists()
    }

    private fun corruptWipeJournal(state: WhiteNoiseAppState) {
        recordUnconfirmedWipe(state)
        File(application.noBackupFilesDir, "account-wipe-cleanup/${accountWipeJournalFileName(leaving)}").writeText("{")
    }

    private fun failContactDetailsKeyReads(): AtomicBoolean {
        val attempted = AtomicBoolean()
        ContactDetailsSecureStore.installKeyProvider(
            object : SecureStoreKeyProvider {
                override fun secretKey(): SecretKey {
                    attempted.set(true)
                    throw GeneralSecurityException("contact-details key unavailable")
                }
            },
        )
        return attempted
    }

    private val nsec = "nsec1" + "q".repeat(58)
}
