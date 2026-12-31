package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.amber.AMBER_CERT
import dev.ipf.whitenoise.android.amber.AmberPublicKeyResult
import dev.ipf.whitenoise.android.amber.Nip55
import dev.ipf.whitenoise.android.amber.installSigner
import dev.ipf.whitenoise.android.ui.onboarding.SignUpProfileDraft
import dev.ipf.whitenoise.android.ui.onboarding.setup.setupSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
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
     * The process stopped after recording native removal but before cleaning local contact data. With no account-list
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
            assertTrue(wiping.wipeAccountAndPurgeVoiceDrafts(leaving).localCleanup.completed)

            val (restarted, detailsAtImport, picturesAtImport) = importAfterWipe(leavingPictures)

            assertNull(detailsAtImport)
            assertFalse(picturesAtImport)
            assertRemoved(restarted, leaving)
            assertKept(restarted, staying)
        }

    /** An unreadable native inventory keeps both accounts' private data and stops a premature import. */
    @Test
    fun anEmptyInventoryKeepsUnconfirmedCleanupOwedAndBlocksImport() =
        runMainLooperTest {
            val wiping = appState(active = leaving)
            seed(wiping, leaving)
            seed(wiping, staying)
            val pictures = pictureDirectory(wiping, leaving)
            recordUnconfirmedWipe(wiping)
            inventoryUnavailable = true
            val engine = RecordingIdentityLoginCalls(loginFails = { error("Login must wait for wipe confirmation") })
            val restarted = appState(identityLoginCalls = engine)

            restarted.refreshAccounts()
            checkNotNull(restarted.mutationsScope.coroutineContext[Job]).children.toList().joinAll()
            assertTrue(restarted.accounts.isEmpty())
            assertKept(restarted, leaving)
            assertKept(restarted, staying)

            for (key in listOf(nsec, anotherNsec)) {
                assertEquals(IdentityImportOutcome.Failed, restarted.identityImport.importIdentity(key))
            }

            assertEquals(IdentityImportOutcome.Failed, restarted.recoverIncompleteIdentitySetup(nsec))
            assertTrue(engine.setupBegins.isEmpty())
            assertTrue(engine.logins.isEmpty())
            assertTrue(engine.recoveries.isEmpty())
            assertEquals(false, restarted.accountWipeCleanupJournal().pendingFor(leaving)?.removed)
            assertTrue(pictures.isDirectory)
            assertKept(restarted, leaving)
            assertKept(restarted, staying)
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
                    detailsAtImport = ContactNicknamePreferences.readNickname(store, leaving, privateContact)
                    picturesAtImport = leavingPictures.exists()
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
            corruptWipeJournal(wiping)

            val restarted = appState(active = staying)
            restarted.settleInterruptedWipes()
            restarted.setActiveAccount(leaving)

            assertEquals(leaving, restarted.activeAccountRef)
            assertKept(restarted, leaving)
            assertEquals(1, leavingPictures.listFiles().orEmpty().size)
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

    /** A corrupt record for an omitted account blocks Amber before inspecting or removing its contact details. */
    @Test
    fun unreadableWipeAndContactDetailsBlockAmberAndKeepTheCleanupNotice() =
        runMainLooperTest {
            val wiping = appState(active = leaving)
            seed(wiping, leaving)
            val pictures = pictureDirectory(wiping, leaving)
            corruptWipeJournal(wiping)
            wiped = true
            val restarted = appState()
            val requested = AtomicBoolean()
            restarted.amberPublicKeyRequest = {
                requested.set(true)
                throw MarmotKitException.ExternalSignerRejected()
            }

            restarted.loginWithAmber()

            assertKept(restarted, leaving)
            assertTrue(pictures.isDirectory)
            assertFalse(requested.get())
            val keyRead = failContactDetailsKeyReads()
            restarted.loginWithAmber()

            assertFalse(keyRead.get())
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
            assertTrue(wiping.wipeAccountAndPurgeVoiceDrafts(leaving).localCleanup.completed)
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

    /** Opens staged setup for the different Amber identity while the prior profile remains protected. */
    @Test
    fun lastProfileAmbiguityAllowsOnlyDifferentAmberIdentityAndKeepsTheOldObligations() =
        runMainLooperTest {
            val wiping = appState(active = leaving)
            seed(wiping, leaving)
            seed(wiping, staying)
            val pictures = pictureDirectory(wiping, leaving)
            recordUnconfirmedWipe(wiping, lastProfile = true)
            inventoryUnavailable = true
            val restarted = appState()
            val signer = Nip55.AMBER_PACKAGE
            application.installSigner(signer, AMBER_CERT)
            val targetIds = mutableListOf<String>()
            var target = account(leaving).accountIdHex.uppercase()
            restarted.amberPublicKeyRequest = { AmberPublicKeyResult(target, signer) }
            amberOnboarding = { requested ->
                targetIds += requested
                assertTrue(hasContactResidue(restarted, pictures))
                inventoryUnavailable = false
                wiped = true
                setupSnapshot().copy(accountIdHex = requested)
            }

            restarted.loginWithAmber()
            assertTrue(targetIds.isEmpty())
            assertEquals(AppText.Resource(R.string.wipe_outcome_local_wipe_incomplete), restarted.toast?.detail)

            target = account(staying).accountIdHex
            restarted.loginWithAmber()
            assertEquals(listOf(target), targetIds)

            assertEquals(target, restarted.accountSetup.controller?.account)
            restarted.accountSetup.close()
            restarted.refreshAccounts()
            checkNotNull(restarted.mutationsScope.coroutineContext[Job]).children.toList().joinAll()
            assertEquals(listOf(staying), restarted.accounts.map { it.label })
            val pending = restarted.readAccountWipeCleanup { pendingFor(leaving) }
            assertEquals(false, pending?.removed)
            assertEquals(true, pending?.editorPending)
            assertEquals(true, pending?.contactPending)
            assertEquals(true, pending?.deviceResiduePending)
            assertKept(restarted, leaving)
            assertKept(restarted, staying)
            assertTrue(pictures.isDirectory)
        }

    /** Creates and activates a profile through stock signup while the prior wipe lacks proof. */
    @Test
    fun freshSignupKeepsTheUnconfirmedWipeOwed() =
        runMainLooperTest {
            val wiping = appState(active = leaving)
            seed(wiping, leaving)
            recordUnconfirmedWipe(wiping, lastProfile = true)
            inventoryUnavailable = true
            val restarted = appState(active = null)

            restarted.beginProfileSignUp()
            val signup = checkNotNull(restarted.pendingProfileSignUp)
            signup.submit(SignUpProfileDraft(name = "New Profile", about = ""))
            while (restarted.activeAccountRef == null) delay(1)
            val created = checkNotNull(createdAccount)
            assertEquals(created.label, restarted.activeAccountRef)
            restarted.refreshAccounts()
            checkNotNull(restarted.mutationsScope.coroutineContext[Job]).children.toList().joinAll()

            assertEquals(listOf(created.label), restarted.accounts.map { it.label })
            val pending = restarted.readAccountWipeCleanup { pendingFor(leaving) }
            assertEquals(false, pending?.removed)
            assertEquals(true, pending?.editorPending)
            assertEquals(true, pending?.contactPending)
            assertEquals(true, pending?.deviceResiduePending)
            assertKept(restarted, leaving)
        }

    /** Replays a user wipe after the prior profile becomes readable again. */
    @Test
    fun returningNativeProfileCanFinishItsWipe() =
        runMainLooperTest {
            val wiping = appState(active = leaving)
            seed(wiping, leaving)
            recordUnconfirmedWipe(wiping, lastProfile = true)
            inventoryUnavailable = true
            val restarted = appState(active = null)
            restarted.refreshAccounts()
            assertKept(restarted, leaving)
            assertEquals(false, restarted.readAccountWipeCleanup { pendingFor(leaving) }?.removed)

            inventoryUnavailable = false
            restarted.refreshAccounts()
            assertTrue(restarted.accounts.any { it.label == leaving })
            restarted.setActiveAccount(leaving)
            assertEquals(leaving, restarted.activeAccountRef)
            assertKept(restarted, leaving)
            val completion = checkNotNull(restarted.signOutAndWipeActiveAccount())
            assertTrue(completion.native.localCleanup.completed)

            assertRemoved(restarted, leaving)
            val record = restarted.readAccountWipeCleanup { pendingFor(leaving) }
            assertTrue(record == null || record.removed && !record.contactPending)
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
            assertTrue(wiping.wipeAccountAndPurgeVoiceDrafts(leaving).localCleanup.completed)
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

    /** Checks the departing profile’s encrypted contact stores at the native entry boundary. */
    private fun hasContactResidue(
        state: WhiteNoiseAppState,
        pictures: File,
    ): Boolean {
        val store = state.contactPictureStore.detailsStore
        return ContactNicknamePreferences.readNickname(store, leaving, privateContact) != null ||
            ContactNotesPreferences.readNotes(store, leaving, privateContact) != null ||
            pictures.exists()
    }

    /** Simulates an unreadable journal after the wipe prepared its record. */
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
    private val anotherNsec = "nsec1" + "p".repeat(58)
}
