package dev.ipf.whitenoise.android.ui.common

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.PersistableBundle
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.clearClipboardIfHolding
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowClipboardManager
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A copied secret leaves the clipboard on its own deadline without removing a clip the user copied later. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [SensitiveClipboardTest.HidingClipboardShadow::class])
class SensitiveClipboardTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val clipboard = context.getSystemService(ClipboardManager::class.java)

    /** Starts with an empty content-read counter and deterministic WorkManager timing. */
    @Before
    fun useTestWork() {
        HidingClipboardShadow.contentReads.set(0)
        useTestWorkManager(context)
    }

    @After
    fun showClipboard() {
        HidingClipboardShadow.hidden = false
    }

    /** The clip is marked sensitive and stays until the deadline, then the app removes it. */
    @Test
    fun copiedSecretIsMarkedSensitiveAndClearedAtTheDeadline() {
        copySensitiveToClipboard(context, "Private key", SECRET)
        val clip = requireNotNull(clipboard.primaryClip)
        assertEquals(SECRET, clip.getItemAt(0).text.toString())
        assertTrue(clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)

        val pending = pendingClear()
        assertEquals(SENSITIVE_CLIP_LIFETIME_MS, pending.initialDelayMillis)
        assertEquals(
            SECRET,
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString(),
        )
        reachDeadline()
        assertFalse(clipboard.hasPrimaryClip())
    }

    /** A replacement with the same label and sensitive flag survives without a content read. */
    @Test
    fun laterClipSurvivesTheDeadline() {
        copySensitiveToClipboard(context, "Private key", SECRET)
        val replacement = ClipData.newPlainText("Private key", OTHER)
        replacement.description.extras =
            PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        clipboard.setPrimaryClip(replacement)
        reachDeadline()
        assertEquals(0, HidingClipboardShadow.contentReads.get())
        assertEquals(
            OTHER,
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString(),
        )
    }

    /** A second secret copy restarts the deadline instead of being cleared by the first one. */
    @Test
    fun secondCopyRestartsTheDeadline() {
        copySensitiveToClipboard(context, "Private key", SECRET)
        val first = pendingClear().id
        copySensitiveToClipboard(context, "Encrypted backup", SECOND_SECRET)
        val replacement = pendingClear()
        assertNotEquals(first, replacement.id)
        assertEquals(SENSITIVE_CLIP_LIFETIME_MS, replacement.initialDelayMillis)
        val firstState =
            WorkManager
                .getInstance(context)
                .getWorkInfoById(first)
                .get()
                ?.state
        assertTrue(firstState == null || firstState == WorkInfo.State.CANCELLED)
        assertEquals(
            SECOND_SECRET,
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString(),
        )
        reachDeadline()
        assertFalse(clipboard.hasPrimaryClip())
    }

    /** The salted digest is still compared: our marked clip with different text is not the copied secret. */
    @Test
    fun sameMarkedClipWithDifferentTextSurvives() {
        copySensitiveToClipboard(context, "Private key", SECRET)
        val clipId = requireNotNull(clipboard.primaryClip).description.extras.getString(CLIP_ID_KEY)
        clipboard.setPrimaryClip(markedClip(OTHER, clipId))
        reachDeadline()
        assertEquals(OTHER, clipboard.primaryClipPlainText(context))
    }

    /** A clear enqueued by an older release, with its unsalted digest, still removes that release's secret. */
    @Test
    fun olderReleaseClearStillRemovesItsSecret() {
        clipboard.setPrimaryClip(markedClip(SECRET, LEGACY_CLIP_ID))
        enqueueLegacyClear(SECRET)
        reachDeadline()
        assertFalse(clipboard.hasPrimaryClip())
    }

    /** An older release's clear compares its digest too, so different text under the same marks survives. */
    @Test
    fun olderReleaseClearKeepsDifferentText() {
        clipboard.setPrimaryClip(markedClip(OTHER, LEGACY_CLIP_ID))
        enqueueLegacyClear(SECRET)
        reachDeadline()
        assertEquals(OTHER, clipboard.primaryClipPlainText(context))
    }

    /** Malformed input cannot name the clip, so each clear removes the secret instead of failing or keeping it. */
    @Test
    fun malformedClearInputClearsAnyway() {
        val mac = ByteArray(DIGEST_BYTES) { 1 }
        val salt = ByteArray(DIGEST_BYTES) { 2 }
        val malformed =
            listOf(
                workDataOf(MAC_KEY to mac, CLIP_ID_KEY to LEGACY_CLIP_ID),
                workDataOf(SALT_KEY to salt, CLIP_ID_KEY to LEGACY_CLIP_ID),
                workDataOf(MAC_KEY to mac, SALT_KEY to ByteArray(0), CLIP_ID_KEY to LEGACY_CLIP_ID),
                workDataOf(MAC_KEY to mac.copyOf(DIGEST_BYTES / 2), SALT_KEY to salt, CLIP_ID_KEY to LEGACY_CLIP_ID),
                workDataOf(LEGACY_DIGEST_KEY to ByteArray(0), CLIP_ID_KEY to LEGACY_CLIP_ID),
            )
        for (input in malformed) {
            clipboard.setPrimaryClip(markedClip(SECRET, LEGACY_CLIP_ID))
            val clear = enqueueClear(input)
            reachDeadline()
            assertFalse(clipboard.hasPrimaryClip())
            val state =
                WorkManager
                    .getInstance(context)
                    .getWorkInfoById(clear)
                    .get()
                    ?.state
            assertEquals(WorkInfo.State.SUCCEEDED, state)
        }
    }

    /** When Android hides the clip from a background app, the app cannot tell whose it is and clears it. */
    @Test
    fun unreadableClipboardIsClearedAnyway() {
        copySensitiveToClipboard(context, "Private key", SECRET)
        HidingClipboardShadow.hidden = true
        reachDeadline()
        HidingClipboardShadow.hidden = false
        assertFalse(clipboard.hasPrimaryClip())
    }

    /** A URI clip pasted as bunker text is cleared, and replacing it with another clip keeps the new text. */
    @Test
    fun spentBunkerLinkClearsOnlyTheMatchingCoercedClip() {
        clipboard.setPrimaryClip(ClipData.newPlainText("Note", OTHER))
        clearClipboardIfHolding(context, BUNKER)
        assertEquals(OTHER, clipboard.primaryClipPlainText(context))

        clipboard.setPrimaryClip(ClipData.newRawUri("Remote signer", Uri.parse(BUNKER)))
        assertEquals(BUNKER, clipboard.primaryClipPlainText(context))
        clearClipboardIfHolding(context, BUNKER)
        assertFalse(clipboard.hasPrimaryClip())
    }

    /** A hidden clipboard gives no evidence that it still holds the spent bunker link. */
    @Test
    fun spentBunkerLinkKeepsAnUnreadableClipboard() {
        clipboard.setPrimaryClip(ClipData.newPlainText("Remote signer", BUNKER))
        HidingClipboardShadow.hidden = true
        clearClipboardIfHolding(context, BUNKER)
        HidingClipboardShadow.hidden = false
        assertEquals(BUNKER, clipboard.primaryClipPlainText(context))
    }

    private fun pendingClear(): WorkInfo = pendingSensitiveClear(context)

    private fun markedClip(
        text: String,
        clipId: String?,
    ): ClipData =
        ClipData.newPlainText("Private key", text).apply {
            description.extras =
                PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    putString(CLIP_ID_KEY, clipId)
                }
        }

    /** Enqueues the clear exactly as the previous release wrote it: an unsalted SHA-256 and the clip identifier. */
    private fun enqueueLegacyClear(text: String) {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        enqueueClear(workDataOf(LEGACY_DIGEST_KEY to digest, CLIP_ID_KEY to LEGACY_CLIP_ID))
    }

    /** Replaces the pending clear with one carrying [input]; returns its work identifier. */
    private fun enqueueClear(input: Data): UUID {
        val request =
            OneTimeWorkRequestBuilder<SensitiveClipboardClearWorker>()
                .setInitialDelay(SENSITIVE_CLIP_LIFETIME_MS, TimeUnit.MILLISECONDS)
                .setInputData(input)
                .build()
        WorkManager
            .getInstance(context)
            .enqueueUniqueWork(SENSITIVE_CLIP_CLEAR_WORK, ExistingWorkPolicy.REPLACE, request)
            .result
            .get()
        return request.id
    }

    private fun reachDeadline() = reachSensitiveClipDeadline(context)

    /** Models Android returning no clip to an app without input focus while a clip still exists. */
    @Implements(ClipboardManager::class)
    class HidingClipboardShadow : ShadowClipboardManager() {
        /** Counts content reads separately from description queries, as Android does. */
        @Implementation
        override fun getPrimaryClip(): ClipData? {
            contentReads.incrementAndGet()
            return if (hidden) null else super.getPrimaryClip()
        }

        /** Models Android hiding clipboard metadata at the same time as the clip. */
        @Implementation
        override fun getPrimaryClipDescription(): ClipDescription? {
            val description = super.getPrimaryClipDescription()
            return description.takeUnless { hidden }
        }

        companion object {
            val contentReads = AtomicInteger()

            @Volatile
            var hidden = false
        }
    }

    private companion object {
        const val SECRET = "nsec1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq"
        const val SECOND_SECRET = "ncryptsec1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq"
        const val OTHER = "meeting notes"
        const val BUNKER = "bunker://test?relay=wss://signer.example"
        const val CLIP_ID_KEY = "dev.ipf.whitenoise.android.sensitive_clip_id"
        const val LEGACY_CLIP_ID = "3f0c6a52-1c1e-4d38-9a39-8f6f3f1d2b77"
        const val MAC_KEY = "copied_hmac_sha256"
        const val SALT_KEY = "copied_hmac_salt"
        const val LEGACY_DIGEST_KEY = "copied_sha256"
        const val DIGEST_BYTES = 32
    }
}
