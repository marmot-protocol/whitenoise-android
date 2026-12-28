package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/** The MarmotKit-backed storage access: partial removals, their cache cleanup, and owner admission. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NativeManageStorageAccessTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** A failure part way returns what was removed and still clears playback copies for it. */
    @Test fun partialFailureCountsAndCleansWhatWasRemoved() =
        runBlocking {
            val native = FakeRemovalNative(failOn = "m2")
            val playback = playbackCopy()
            val removed = access(native).removeAttachments(listOf(attachment("m1", 10), attachment("m2", 20)))
            assertEquals(1L, removed)
            assertEquals(listOf("m1", "m2"), native.removals)
            assertFalse(playback.exists())
        }

    /** A failure before anything was removed fails the action and leaves every copy alone. */
    @Test fun failureBeforeAnyRemovalRethrowsWithoutCleanup() =
        runBlocking {
            val playback = playbackCopy()
            try {
                access(FakeRemovalNative(failOn = "m1")).removeAttachments(listOf(attachment("m1", 10)))
                fail("expected the removal to fail")
            } catch (expected: IllegalStateException) {
                assertEquals("remove m1", expected.message)
            }
            assertTrue(playback.exists())
        }

    @Test fun avatarCacheDeletionFailureStillCleansPlaybackCopies() =
        runBlocking {
            val playback = playbackCopy()
            val avatarRoot = File(context.cacheDir, MediaCacheDirs.DISPLAY_AVATARS)
            val accountDir = avatarRoot.resolve("acct-${sha256(ACCOUNT.encodeToByteArray()).toHex()}")
            accountDir.mkdirs()
            val retained = accountDir.resolve("picture.enc").apply { writeText("fixture") }
            Files.setPosixFilePermissions(accountDir.toPath(), PosixFilePermissions.fromString("r-x------"))
            try {
                val access = access(FakeRemovalNative(failOn = null))
                val failure = runCatching { access.clearCaches() }.exceptionOrNull()
                assertTrue(failure is IllegalStateException)
                assertEquals("Could not clear display avatar files", failure?.message)
                assertTrue(retained.exists())
                assertFalse(playback.exists())
            } finally {
                Files.setPosixFilePermissions(accountDir.toPath(), PosixFilePermissions.fromString("rwx------"))
                accountDir.deleteRecursively()
            }
        }

    /** A retired owner is refused before any native call. */
    @Test fun retiredOwnerMakesNoNativeCall() =
        runBlocking {
            val native = FakeRemovalNative(failOn = null)
            try {
                access(native, owns = false).removeAttachments(listOf(attachment("m1", 10)))
                fail("expected the retired owner to be refused")
            } catch (_: CancellationException) {
                // Expected, the screen drops the late action.
            }
            assertTrue(native.removals.isEmpty())
        }

    /** Zero-count native cleanup still catches an older journal backlog for every bulk mutation. */
    @Test fun zeroCountBulkMutationsEachRequestJournalDrain() =
        runBlocking {
            var requests = 0
            val access = access(FakeRemovalNative(null), requestDrain = { requests++ })
            access.setKeepMedia(KeepMediaPeriod.Forever)
            access.removeOlderThan(100, null)
            access.removeChat("group")
            assertEquals(3, requests)
        }

    /** Native failure may follow a committed removal; the final hook cannot depend on the returned count. */
    @Test fun failureStillRequestsJournalAndRetiredOwnerDoesNot() =
        runBlocking {
            var requests = 0
            val native = FakeRemovalNative("m1")
            val items = listOf(attachment("m1", 10))
            runCatching { access(native, requestDrain = { requests++ }).removeAttachments(items) }
            assertEquals(1, requests)
            runCatching { access(native, owns = false, requestDrain = { requests++ }).removeAttachments(items) }
            assertEquals(1, requests)
        }

    /** An interrupted native command still schedules cleanup under admitted mutation ownership. */
    @Test fun cancellationStillRequestsJournalDrain() =
        runBlocking {
            var requests = 0
            val native = FakeRemovalNative(null, cancel = true)
            val items = listOf(attachment("m1", 10))
            runCatching { access(native, requestDrain = { requests++ }).removeAttachments(items) }
            assertEquals(1, requests)
        }

    /** Access over [native] for one account, owned while [owns] holds. */
    private fun access(
        native: FakeRemovalNative,
        owns: Boolean = true,
        requestDrain: suspend () -> Unit = {},
    ): NativeManageStorageAccess {
        val runtime = AppMarmotRuntime(rootPath = "test", marmot = native.marmot)
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = ACCOUNT,
                initialMarmotRuntime = runtime,
            )
        return NativeManageStorageAccess(ACCOUNT, runtime, state, owns = { owns }, requestDrain = requestDrain)
    }

    /** An unheld voice playback copy, which a successful removal clears. */
    private suspend fun playbackCopy(): File {
        (context.applicationContext as? WhiteNoiseApplication)?.awaitStartupPlaybackSweepForTests()
        val directory = File(context.cacheDir, MediaCacheDirs.VOICE).apply { mkdirs() }
        return directory.resolve("copy.ogg").apply { writeText("x") }
    }

    /** Resolves every attachment to a local reference and removes it, failing on [failOn]. */
    private class FakeRemovalNative(
        private val failOn: String?,
        private val cancel: Boolean = false,
    ) {
        val removals = mutableListOf<String>()
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, arguments ->
                when (method.name.substringBefore('-')) {
                    "attachmentLocalAssets" -> {
                        val targets = requireNotNull(arguments)[2] as List<*>
                        targets.map { localAssetFixture("ref:${messageId(it)}", 10uL) }
                    }
                    "controlAttachment" -> remove((requireNotNull(arguments)[1] as String).removePrefix("ref:"))
                    "clearAvatarCache" -> Unit
                    "setAttachmentKeepMedia", "removeAttachmentsOlderThan", "removeChatAttachments" ->
                        if (method.returnType == Long::class.javaPrimitiveType) 0L else 0uL
                    "toString" -> "FakeRemovalNative"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === arguments?.firstOrNull()
                    else -> error("Unexpected Marmot call: ${method.name}")
                }
            } as MarmotInterface

        /** Records the removal of [message], failing when it is [failOn]. */
        private fun remove(message: String): Boolean {
            removals += message
            if (cancel) throw CancellationException("native cancelled")
            check(message != failOn) { "remove $message" }
            return true
        }

        /** The message ID of one local target. */
        private fun messageId(target: Any?): String = (target as AttachmentLocalTargetFfi).messageIdHex
    }

    private companion object {
        const val ACCOUNT = "account"
    }
}
