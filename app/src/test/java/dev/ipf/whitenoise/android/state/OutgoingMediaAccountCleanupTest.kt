package dev.ipf.whitenoise.android.state

import android.app.Application
import android.net.Uri
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.captureSharedPlaintextWrite
import dev.ipf.whitenoise.android.media.deleteUnkeptOriginals
import dev.ipf.whitenoise.android.media.recordSharedPlaintextWipe
import dev.ipf.whitenoise.android.media.recoverSharedPlaintextWipes
import dev.ipf.whitenoise.android.media.withSharedPlaintextWrite
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.ui.conversation.media.createImageCaptureFile
import dev.ipf.whitenoise.android.ui.conversation.media.fileProviderUri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

/** A leaving account's photos go, even after an interrupted wipe or sign-out, and a survivor's stay. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OutgoingMediaAccountCleanupTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val context: Application = RuntimeEnvironment.getApplication().also(::prepareWipeAccountDirectory)
    private val noBackup get() = context.noBackupFilesDir

    /** A restart after an interrupted wipe finishes removing the account's photos. */
    @Test
    fun startupFinishesAnInterruptedWipe() =
        runBlocking {
            val original = appState(listOf(account(LEAVING), account(SURVIVING)))
            val leaving = seed(LEAVING)
            val surviving = seed(SURVIVING)
            val legacy = seedLegacyCache()
            val shareAccount = account(LEAVING).accountIdHex
            assertTrue(original.prepareAccountWipeCleanup(LEAVING, shareAccount, retireSession = true))

            recover(appState(listOf(account(SURVIVING))))

            assertGone(leaving.journaled + leaving.loose + legacy.loose)
            assertPresent(surviving.journaled + legacy.journaled)
        }

    /** A restart after an interrupted plain sign-out finishes removing the account's photos. */
    @Test
    fun startupFinishesAnInterruptedSignOut() =
        runBlocking {
            val original = appState(listOf(account(LEAVING), account(SURVIVING)))
            val leaving = seed(LEAVING)
            val surviving = seed(SURVIVING)
            val legacy = seedLegacyCache()
            original.prepareSignOutCleanup(LEAVING)

            recover(appState(listOf(account(LEAVING, signedOut = true), account(SURVIVING))))

            assertGone(leaving.journaled + leaving.loose + legacy.loose)
            assertPresent(surviving.journaled + legacy.journaled)
        }

    /**
     * A survivor's send cannot be journaled between cleanup reading ownership and deleting, and one whose capture
     * that deletion took is refused.
     */
    @Test
    fun aSurvivorsAdmissionWaitsForTheCleanupDeletion() =
        runBlocking {
            val state = appState(listOf(account(LEAVING), account(SURVIVING)))
            val admitted = seed(SURVIVING)
            val late = requireNotNull(createImageCaptureFile(context)).apply { writeText("late") }
            val send = earlyOutgoingMediaOperation(SURVIVING, fileProviderUri(context, late), id = "op-late")
            var accepted: Boolean? = null
            val admission = Thread { accepted = state.attachmentCollections.start(send) }
            var admittedDuringDeletion = false

            assertTrue(
                state.deleteDepartingOutgoingMedia(LEAVING) { directory, kept, eligible ->
                    if (admission.state == Thread.State.NEW) {
                        admission.start()
                        awaitParkedOrFinished(admission)
                        admittedDuringDeletion = !admission.isAlive
                    }
                    deleteUnkeptOriginals(directory, kept, eligible)
                },
            )
            admission.join(TIMEOUT_MS)

            assertFalse("the admission ran inside the cleanup", admittedDuringDeletion)
            assertFalse("the admission finished", admission.isAlive)
            assertFalse("the cleanup left the unjournaled capture in place", late.exists())
            assertEquals("a send without its capture was accepted", false, accepted)
            assertFalse(send.id in state.attachmentCollections.operations.value)
            val recorded = AttachmentCollectionJournal(noBackup).read(SURVIVING, "group")
            assertFalse(recorded.any { it.id == send.id })
            assertPresent(admitted.journaled)
            assertEquals(listOf("capture", "copy"), admitted.journaled.map(File::readText))
        }

    /** A send already waiting for its first write when cleanup reads ownership keeps its capture and is accepted. */
    @Test
    fun aWaitingAdmissionKeepsItsCapture() {
        val state = appState(listOf(account(LEAVING), account(SURVIVING)))
        val capture = requireNotNull(createImageCaptureFile(context)).apply { writeText("late") }
        val send = earlyOutgoingMediaOperation(SURVIVING, fileProviderUri(context, capture), id = "op-waiting")
        val release = CountDownLatch(1)
        val gate = Thread { onAttachmentCollectionJournal { release.await() } }
        val cleanup =
            FutureTask {
                state.attachmentCollections.withJournaledOriginals { kept ->
                    deleteUnkeptOriginals(checkNotNull(capture.parentFile), checkNotNull(kept))
                }
            }
        var accepted: Boolean? = null
        val admission = Thread { accepted = state.attachmentCollections.start(send) }
        val threads = listOf(gate, Thread(cleanup), admission)
        try {
            threads.forEach {
                it.start()
                awaitParkedOrFinished(it)
                assertEquals(Thread.State.WAITING, it.state)
            }
        } finally {
            release.countDown()
            threads.forEach { it.join(TIMEOUT_MS) }
        }

        assertTrue(threads.none(Thread::isAlive))
        assertTrue("cleanup must have succeeded before admission", cleanup.get())
        assertEquals(true, accepted)
        assertEquals("late", capture.readText())
        val recorded = AttachmentCollectionJournal(noBackup).read(SURVIVING, "group")
        assertEquals(listOf(send.id), recorded.map { it.id })
    }

    /** A wipe stopped before native removal does not widen a later inactive wipe of the same account. */
    @Test
    fun anInterruptedActiveWipeDoesNotWidenALaterInactiveWipe() =
        runBlocking {
            val both = listOf(account(LEAVING), account(SURVIVING))
            val state = appState(both)
            val leaving = seed(LEAVING)
            val legacy = seedLegacyCache()
            val shareAccount = account(LEAVING).accountIdHex
            assertTrue(state.prepareAccountWipeCleanup(LEAVING, shareAccount, retireSession = true))

            forgetLiveSharedPlaintextWipes()
            val restarted = appState(both, activeAccountRef = SURVIVING)
            assertTrue(restarted.prepareAccountWipeCleanup(LEAVING, shareAccount, retireSession = false))
            restarted.wipeDecryptedMediaFromDisk(LEAVING, retireSession = false)

            assertGone(leaving.journaled)
            assertPresent(leaving.loose + legacy.journaled + legacy.loose)
        }

    @Test
    fun anInterruptedSignOutDoesNotWidenALaterInactiveWipe() {
        runBlocking { assertInactiveWipeKeepsLegacyAfterSignOutIntent(interruptedActiveWipe = false) }
    }

    @Test
    fun interruptedActiveWipeAndSignOutDoNotWidenALaterInactiveWipe() =
        runBlocking { assertInactiveWipeKeepsLegacyAfterSignOutIntent(interruptedActiveWipe = true) }

    private suspend fun assertInactiveWipeKeepsLegacyAfterSignOutIntent(interruptedActiveWipe: Boolean) {
        val both = listOf(account(LEAVING), account(SURVIVING))
        val state = appState(both)
        val leaving = seed(LEAVING)
        val legacy = seedLegacyCache()
        val shareAccount = account(LEAVING).accountIdHex
        if (interruptedActiveWipe) {
            assertTrue(state.prepareAccountWipeCleanup(LEAVING, shareAccount, retireSession = true))
        }
        assertTrue(state.prepareSignOutCleanup(LEAVING))

        forgetLiveSharedPlaintextWipes()
        val restarted = appState(both, activeAccountRef = SURVIVING)
        assertTrue(restarted.prepareAccountWipeCleanup(LEAVING, shareAccount, retireSession = false))
        restarted.wipeDecryptedMediaFromDisk(LEAVING, retireSession = false)

        assertGone(leaving.journaled)
        assertPresent(leaving.loose + legacy.journaled + legacy.loose)
    }

    @Test
    fun aConfirmedSignOutStillRetiresLegacyMediaDuringAnInactiveWipe() =
        runBlocking {
            val leaving = account(LEAVING)
            val survivor = account(SURVIVING)
            val state = appState(listOf(leaving, survivor))
            val legacy = seedLegacyCache()
            assertTrue(state.prepareSignOutCleanup(LEAVING))

            val restarted = appState(listOf(account(LEAVING, signedOut = true), survivor), activeAccountRef = SURVIVING)
            assertTrue(restarted.prepareAccountWipeCleanup(LEAVING, leaving.accountIdHex, retireSession = false))
            restarted.wipeDecryptedMediaFromDisk(LEAVING, retireSession = false)

            assertGone(legacy.loose)
            assertPresent(legacy.journaled)
        }

    /** Waits until [thread] parks on the journal queue or a latch, or finishes without waiting. */
    private fun awaitParkedOrFinished(thread: Thread) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (thread.isAlive && thread.state != Thread.State.WAITING) {
            check(System.currentTimeMillis() < deadline) { "thread never parked" }
            Thread.sleep(POLL_MS)
        }
    }

    /** Signing out of the active account keeps what another account's send still needs. */
    @Test
    fun signOutKeepsTheSurvivorsJournaledPhotos() =
        runBlocking {
            val state = appState(listOf(account(LEAVING), account(SURVIVING)))
            val leaving = seed(LEAVING)
            val surviving = seed(SURVIVING)

            assertTrue(state.wipeSignedOutMedia(LEAVING))

            assertGone(leaving.journaled + leaving.loose)
            assertPresent(surviving.journaled)
        }

    /** A collection waiting on its provider cannot stage a private copy after sign-out has cleared the account. */
    @Test
    fun signOutFencesACollectionWaitingForItsFirstWrite() =
        runBlocking {
            val state = appState(listOf(account(LEAVING), account(SURVIVING)))
            val existing = seed(LEAVING)
            val copy = existing.journaled.last()
            val permit = captureSharedPlaintextWrite(LEAVING)
            val release = CompletableDeferred<Unit>()
            val staging =
                async {
                    release.await()
                    runCatching { withSharedPlaintextWrite(permit) { copy.writeText("late write") } }
                }

            try {
                assertTrue(state.wipeSignedOutMedia(LEAVING))
            } finally {
                release.complete(Unit)
            }

            assertTrue(staging.await().isFailure)
            assertGone(existing.journaled + existing.loose)
        }

    /** Wiping the active account keeps what another account's send still needs. */
    @Test
    fun activeWipeKeepsTheSurvivorsJournaledPhotos() =
        runBlocking {
            val state = appState(listOf(account(LEAVING), account(SURVIVING)))
            val leaving = seed(LEAVING)
            val surviving = seed(SURVIVING)

            state.wipeDecryptedMediaFromDisk(LEAVING, retireSession = true)

            assertGone(leaving.journaled + leaving.loose)
            assertPresent(surviving.journaled)
        }

    /** An inactive account's own journaled photos are deleted before anything is reported as left behind. */
    @Test
    fun inactiveWipeDoesNotReportPhotosItDeletes() =
        runBlocking {
            val state = appState(listOf(account(SURVIVING), account(LEAVING)), activeAccountRef = SURVIVING)
            val leaving = seed(LEAVING)
            val surviving = seed(SURVIVING)
            assertTrue((leaving.loose + surviving.loose).all(File::delete))
            assertNull(state.wipeDecryptedMediaFromDisk(LEAVING, retireSession = false))

            assertGone(leaving.journaled)
            assertPresent(surviving.journaled)
        }

    /** A collection copy the filesystem refuses to delete keeps sign-out from reporting a clean result. */
    @Test
    fun signOutReportsAnUndeletableCopy() =
        runBlocking {
            val state = appState(listOf(account(LEAVING), account(SURVIVING)))
            val copy = seed(LEAVING).journaled.last()
            val directory = checkNotNull(copy.parentFile)
            assertTrue(directory.setWritable(false))
            try {
                assumeFalse(directory.canWrite())
                assertFalse(state.wipeSignedOutMedia(LEAVING))
                assertTrue(copy.exists())
            } finally {
                assertTrue(directory.setWritable(true))
            }
            assertTrue(state.wipeSignedOutMedia(LEAVING))
            assertFalse(copy.exists())
        }

    /** While a survivor's record cannot be read, its photos stay and the wipe reports itself incomplete. */
    @Test
    fun anUnreadableSurvivorRecordKeepsPhotosAndFailsTheWipe() =
        runBlocking {
            val state = appState(listOf(account(LEAVING), account(SURVIVING)))
            val surviving = seed(SURVIVING)
            val record =
                File(noBackup, "attachment_collections")
                    .walkTopDown()
                    .single(File::isFile)
            assertTrue(record.setReadable(false))
            try {
                assumeFalse(record.canRead())
                assertFalse(state.wipeSignedOutMedia(LEAVING))
                assertPresent(surviving.journaled)
            } finally {
                assertTrue(record.setReadable(true))
            }
        }

    /** A sign-out replay cannot sweep a capture created by the surviving account after the original attempt. */
    @Test
    fun replayKeepsACaptureCreatedAfterSignOut() =
        runBlocking {
            val original = appState(listOf(account(LEAVING), account(SURVIVING)))
            val leaving = seed(LEAVING)
            val surviving = seed(SURVIVING)
            val survivorRecord =
                attachmentCollectionJournalDirectory(noBackup)
                    .walkTopDown()
                    .single { it.name == "${journalHash("op-$SURVIVING")}.json" }
            val readable = survivorRecord.readBytes()
            survivorRecord.writeText("{truncated")
            assertTrue(original.prepareSignOutCleanup(LEAVING))
            val restarted = appState(listOf(account(LEAVING, signedOut = true), account(SURVIVING)))
            assertFalse(restarted.clearWipedDrafts(LEAVING, reportFailure = false))

            val newCapture = requireNotNull(createImageCaptureFile(context)).apply { writeText("new capture") }
            survivorRecord.writeBytes(readable)
            assertTrue(restarted.clearWipedDrafts(LEAVING))

            assertGone(leaving.journaled + leaving.loose)
            assertPresent(surviving.journaled)
            assertEquals("new capture", newCapture.readText())
            assertNull(restarted.readAccountWipeCleanup { pendingFor(LEAVING) })
        }

    /** A capture created between the replay's ownership lookup and unlink is outside its deletion scope. */
    @Test
    fun replayKeepsACaptureCreatedDuringTheDeleteCallback() =
        runBlocking {
            val state = appState(listOf(account(LEAVING, signedOut = true), account(SURVIVING)))
            val old = requireNotNull(createImageCaptureFile(context))
            val scope = state.outgoingOriginalsAtDeparture()
            var newCapture: File? = null

            assertTrue(
                state.deleteDepartingOutgoingMedia(LEAVING, originalsAtDeparture = scope) { directory, kept, eligible ->
                    if (directory == old.parentFile) {
                        newCapture = requireNotNull(createImageCaptureFile(context))
                    }
                    deleteUnkeptOriginals(directory, kept, eligible)
                },
            )

            assertFalse(old.exists())
            assertTrue(requireNotNull(newCapture).isFile)
        }

    /** A last-account retry must leave a capture made by an account published while the retry was in flight. */
    @Test
    fun emptyInventoryReplayKeepsACaptureCreatedAfterAnotherAccountIsPublished() =
        runBlocking {
            val state = appState(emptyList())
            val journal = state.accountWipeCleanupJournal()
            val cleanup = AccountWipeCleanup(LEAVING, null, deviceResiduePending = true)
            assertTrue(journal.record(cleanup))
            val emptyInventory = state.accountListLifetime.capture()
            val (retry, capture) =
                state.scopedSettings.saveOrder.withLock {
                    val work =
                        async {
                            state.finishAccountWipeCleanup(
                                cleanup.copy(removed = true),
                                PrivateShareFiles(context),
                                deviceEmpty = true,
                                accountListToken = emptyInventory,
                            ) { state.accountListLifetime.isCurrent(emptyInventory) }
                        }
                    // Removal is saved before the retry waits for the scoped-settings lock.
                    withTimeout(TIMEOUT_MS) {
                        while (journal.pendingFor(LEAVING)?.removed != true) delay(POLL_MS)
                    }
                    state.accountListLifetime.advance {
                        state.publishRefreshedAccountList(Result.success(listOf(account(SURVIVING))))
                    }
                    work to requireNotNull(createImageCaptureFile(context)).apply { writeText("new account's photo") }
                }

            val finished = retry.await()
            assertTrue("the new account's capture must survive the empty-inventory retry", capture.isFile)
            assertEquals("new account's photo", capture.readText())
            assertFalse(finished)
            assertTrue(journal.pendingFor(LEAVING)?.deviceResiduePending == true)
        }

    /** A removed chat cannot keep its copies while an unrelated record temporarily blocks original cleanup. */
    @Test
    fun invalidatedConversationRetriesItsOriginalCleanup() {
        val state = appState(listOf(account(LEAVING), account(SURVIVING)))
        val leaving = seed(LEAVING)
        val surviving = seed(SURVIVING)
        val survivorRecord =
            attachmentCollectionJournalDirectory(noBackup)
                .walkTopDown()
                .single { it.name == "${journalHash("op-$SURVIVING")}.json" }
        val readable = survivorRecord.readBytes()
        survivorRecord.writeText("{truncated")

        state.attachmentCollections.invalidateConversation(LEAVING, "group", deleted = true)
        awaitAttachmentCollectionJournal()
        val restarted = AttachmentCollectionJournal(noBackup, draftSources = CollectionDraftSourceFiles(context))
        assertTrue(restarted.read(LEAVING, "group").isEmpty())
        assertGone(leaving.journaled.drop(1))
        assertPresent(leaving.journaled.take(1) + surviving.journaled)

        val next = earlyOutgoingMediaOperation(LEAVING, Uri.parse("content://provider/new"), id = "rejoined")
        assertTrue(restarted.write(next))
        survivorRecord.writeBytes(readable)
        restarted.sweepExpired()
        assertEquals(listOf(next.id), restarted.read(LEAVING, "group").map { it.id })

        assertGone(leaving.journaled)
        assertPresent(surviving.journaled)
    }

    /** A damaged record that may still hold photos delays activation until its ownership can be read. */
    @Test
    fun anAgedMalformedSurvivorRecordKeepsItsPhotoAndDefersActivation() =
        runBlocking {
            val original = appState(listOf(account(LEAVING), account(SURVIVING)))
            val leaving = seed(LEAVING)
            val surviving = seed(SURVIVING)
            val damagedCapture = requireNotNull(createImageCaptureFile(context)).apply { writeText("damaged source") }
            val damaged =
                earlyOutgoingMediaOperation(
                    SURVIVING,
                    fileProviderUri(context, damagedCapture),
                    id = "damaged",
                )
            var now = System.currentTimeMillis()
            val journal =
                AttachmentCollectionJournal(
                    noBackup,
                    clock = { now },
                    draftSources = CollectionDraftSourceFiles(context),
                )
            assertTrue(journal.write(damaged))
            val record =
                attachmentCollectionJournalDirectory(noBackup).walkTopDown().single {
                    it.name == "${journalHash(damaged.id)}.json"
                }
            val readable = record.readBytes()
            record.writeText("{truncated")
            assertTrue(record.setLastModified(now))
            assertTrue(original.prepareSignOutCleanup(LEAVING))
            val restarted = appState(listOf(account(LEAVING, signedOut = true), account(SURVIVING)))

            assertFalse(restarted.clearWipedDrafts(LEAVING, reportFailure = false))
            assertPresent(surviving.journaled + leaving.journaled.first() + damagedCapture)

            now += MALFORMED_COLLECTION_RECORD_TTL_MS + 1
            AttachmentCollectionRegistry(journal).sweepExpired()

            assertFalse(restarted.clearWipedDrafts(LEAVING, reportFailure = false))
            assertPresent(surviving.journaled + leaving.journaled.first() + damagedCapture + record)
            record.writeBytes(readable)
            assertTrue(restarted.clearWipedDrafts(LEAVING))
            assertNull(restarted.readAccountWipeCleanup { pendingFor(LEAVING) })
            assertGone(leaving.journaled + leaving.loose)
            assertPresent(surviving.journaled + damagedCapture)
        }

    /** A positively source-free damaged record stops blocking activation once the retention window ends. */
    @Test
    fun anAgedMalformedRecordWithoutSourcesLetsAnotherAccountFinishSignOut() =
        runBlocking {
            // A legacy folder for imported drafts is not a camera or paste original owned by the damaged record.
            val paste = File(context.cacheDir, MediaCacheDirs.COMPOSER_PASTE)
            File(paste, "native_drafts").mkdirs()
            val original = appState(listOf(account(LEAVING), account(SURVIVING)))
            val source = Uri.parse("content://external.provider/picture")
            var now = System.currentTimeMillis()
            val journal =
                AttachmentCollectionJournal(
                    noBackup,
                    clock = { now },
                    draftSources = CollectionDraftSourceFiles(context),
                )
            assertTrue(journal.write(earlyOutgoingMediaOperation(SURVIVING, source)))
            val record = attachmentCollectionJournalDirectory(noBackup).walkTopDown().single(File::isFile)
            record.writeText("{truncated")
            assertTrue(record.setLastModified(now))
            assertTrue(original.prepareSignOutCleanup(LEAVING))
            val restarted = appState(listOf(account(LEAVING, signedOut = true), account(SURVIVING)))
            assertFalse(restarted.clearWipedDrafts(LEAVING, reportFailure = false))

            now += MALFORMED_COLLECTION_RECORD_TTL_MS + 1
            AttachmentCollectionRegistry(journal).sweepExpired()

            assertTrue(restarted.clearWipedDrafts(LEAVING))
            assertNull(restarted.readAccountWipeCleanup { pendingFor(LEAVING) })
            assertFalse(record.exists())
        }

    /** A restart between saving the wipe intent and the native wipe keeps the signed-in account's queued send. */
    @Test
    fun restartBeforeTheNativeWipeKeepsTheQueuedSend() =
        runBlocking {
            val state = appState(listOf(account(LEAVING), account(SURVIVING)))
            val leaving = seed(LEAVING)
            val shareAccount = account(LEAVING).accountIdHex
            assertTrue(state.prepareAccountWipeCleanup(LEAVING, shareAccount, retireSession = true))
            assertTrue(recordSharedPlaintextWipe(context, LEAVING))
            forgetLiveSharedPlaintextWipes()

            recoverSharedPlaintextWipes(context) { _, error -> throw AssertionError(error) }

            assertPresent(leaving.journaled)
            assertEquals(1, AttachmentCollectionJournal(noBackup).read(LEAVING, "group").size)
        }

    /** A refused wipe followed by a refused sign-out never turns into a purge when the account is opened again. */
    @Test
    fun aRefusedSignOutAfterARefusedWipeKeepsTheQueuedSend() =
        runBlocking {
            val state = appState(listOf(account(LEAVING), account(SURVIVING)))
            val leaving = seed(LEAVING)
            val shareAccount = account(LEAVING).accountIdHex
            assertTrue(state.prepareAccountWipeCleanup(LEAVING, shareAccount, retireSession = true))
            assertTrue(state.prepareSignOutCleanup(LEAVING))

            assertTrue(state.clearWipedDrafts(LEAVING))

            assertPresent(leaving.journaled + leaving.loose)
            assertEquals(false, state.readAccountWipeCleanup { pendingFor(LEAVING) }?.voicePending)
        }

    /** A legacy camera file that cannot be deleted keeps the record and the obligation until a retry removes it. */
    @Test
    fun anUndeletableLegacyCameraFileIsRetriedBeforeSignOutSettles() =
        runBlocking {
            val state = appState(listOf(account(LEAVING), account(SURVIVING)))
            val legacy = File(File(context.cacheDir, MediaCacheDirs.CAMERA), "capture_42.jpg")
            val child = File(legacy, "child")
            assertTrue(legacy.mkdirs())
            child.writeText("held")
            val uri = Uri.parse("content://${context.packageName}.fileprovider/camera/${legacy.name}")
            assertTrue(AttachmentCollectionJournal(noBackup).write(earlyOutgoingMediaOperation(LEAVING, uri)))
            assertTrue(state.prepareSignOutCleanup(LEAVING))

            assertFalse(state.wipeSignedOutMedia(LEAVING))
            assertTrue(legacy.exists())
            assertEquals(setOf(legacy.name), AttachmentCollectionJournal(noBackup).originalNames())

            child.delete()
            recover(appState(listOf(account(LEAVING, signedOut = true), account(SURVIVING))))

            assertFalse(legacy.exists())
        }

    /** Drops the in-process ownership of pending wipes, as a new process starts without it. */
    private fun forgetLiveSharedPlaintextWipes() {
        val field =
            Class
                .forName("dev.ipf.whitenoise.android.media.SharedPlaintextFilesKt")
                .getDeclaredField("pendingLiveWipes")
                .apply { isAccessible = true }
        (field.get(null) as MutableSet<*>).clear()
    }

    private fun seed(account: String) = seedOutgoingMedia(context, account)

    /** Older builds' cache captures: one a survivor's send names, and one no record names. */
    private fun seedLegacyCache(): SeededOutgoingMedia {
        val journal = AttachmentCollectionJournal(noBackup)
        val folders = listOf(MediaCacheDirs.CAMERA to "capture", MediaCacheDirs.COMPOSER_PASTE to "paste")
        val (named, loose) =
            folders
                .map { (folder, prefix) ->
                    val directory = File(context.cacheDir, folder).apply { mkdirs() }
                    val capture = File(directory, "${prefix}_101.jpg").apply { writeText("survivor") }
                    val spare = File(directory, "${prefix}_102.jpg").apply { writeText("loose") }
                    val uri = Uri.parse("content://${context.packageName}.fileprovider/$folder/${capture.name}")
                    assertTrue(journal.write(earlyOutgoingMediaOperation(SURVIVING, uri, id = "op-legacy-$prefix")))
                    capture to spare
                }.unzip()
        return SeededOutgoingMedia(journaled = named, loose = loose)
    }

    /** Runs the startup retry a new process would, without any in-process cleanup from the interrupted one. */
    private suspend fun recover(restarted: WhiteNoiseAppState) {
        restarted.scheduleAccountResidueReconciliation(restarted.accounts, restarted.accountListLifetime.advance())
        withTimeout(TIMEOUT_MS) {
            while (restarted.readAccountWipeCleanup { pendingFor(LEAVING) } != null) delay(POLL_MS)
        }
    }

    private fun assertGone(files: List<File>) = assertEquals(emptyList<File>(), files.filter(File::exists))

    private fun assertPresent(files: List<File>) = assertEquals(files, files.filter(File::exists))

    private fun account(
        label: String,
        signedOut: Boolean = false,
    ) = StateRecords.accountSummary(
        label = label,
        accountIdHex = "%08x".format(label.hashCode()),
        localSigning = true,
        externalSigning = false,
        signedOut = signedOut,
    )

    private fun appState(
        accounts: List<AccountSummaryFfi>,
        activeAccountRef: String = LEAVING,
    ): WhiteNoiseAppState {
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { null },
                accounts = accounts,
                activeAccountRef = activeAccountRef,
            )
        val runtime = WhiteNoiseAppState::class.java.getDeclaredField("marmotRuntime").apply { isAccessible = true }
        runtime.set(state, AppMarmotRuntime(rootPath = "test", marmot = marmot))
        return state
    }

    @Suppress("UNCHECKED_CAST")
    private val marmot =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            when (method.name) {
                "listAccounts" -> listOf(account(SURVIVING))
                "accountNip65Relays" -> {
                    val account = arguments?.firstOrNull() as? String ?: ""
                    if (account == SURVIVING) emptyList<String>() else throw MarmotKitException.UnknownAccount(account)
                }
                "attachmentDownloadPolicy" -> AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
                "accountUnreadSummary", "chatList" -> emptyList<Any>()
                "toString" -> "OutgoingMediaAccountCleanupMarmotFake"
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

    private companion object {
        const val LEAVING = "leaving"
        const val SURVIVING = "surviving"
        const val TIMEOUT_MS = 20_000L
        const val POLL_MS = 10L
    }
}
