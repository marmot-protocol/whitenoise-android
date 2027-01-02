package dev.ipf.whitenoise.android.state

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

/** Distinguish native storage failures from a committed removal using only a disposable loopback identity. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class AccountWipeStorageDeviceTest {
    /** Exercise the pinned binding and the Android deletion check against the same real profile directory. */
    @Test
    fun inaccessibleRecordKeepsOriginalsUntilNativeRemoval() =
        runBlocking(Dispatchers.IO) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            MarmotAndroid.initialize(context)
            val root = Files.createTempDirectory(context.cacheDir.toPath(), "wipe-proof-").toFile()
            try {
                LoopbackNostrRelay().use { relay ->
                    withTimeout(90_000L) { exerciseRemoval(root, listOf(relay.url)) }
                }
            } finally {
                root.deleteRecursively()
            }
            Unit
        }

    /** The only native identity eligible for removal is created in this test's new cache directory. */
    private suspend fun exerciseRemoval(
        root: File,
        relays: List<String>,
    ) {
        val runtime =
            Marmot.newWithConfiguration(
                root.path,
                relays,
                MarmotOptions(
                    relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK,
                    deployment =
                        marmotDeploymentWhiteNoise().copy(
                            recoveryOperatedRelays = relays,
                            discoveryIndexerRelays = relays,
                            newGroupMediaEndpoints = emptyList(),
                        ),
                ),
            )
        try {
            runtime.start()
            val account = runtime.createIdentity(relays, relays).label
            val parent = root.resolve("accounts")
            val directory = parent.resolve(account)
            check(directory.parentFile == parent && directory.isDirectory)
            assertFalse(runtime.confirmsRemovalForMediaCleanup(account, parent))
            denyRecordAccess(runtime, account, parent, directory)
            assertTrue(runtime.signOutAndWipe(account).localCleanup.completed)
            assertTrue(runtime.listAccounts().isEmpty())
            assertTrue(runtime.confirmsRemovalForMediaCleanup(account, parent))
        } finally {
            withContext(NonCancellable) { runtime.shutdownAndClose() }
        }
    }

    /** Removing search permission makes a metadata check inside this directory fail even though it exists. */
    private fun denyRecordAccess(
        runtime: Marmot,
        account: String,
        parent: File,
        directory: File,
    ) {
        check(directory.setExecutable(false, false))
        try {
            val failure = runCatchingException { runtime.accountNip65Relays(account) }.exceptionOrNull()
            assertTrue(failure is MarmotKitException)
            assertFalse(runtime.confirmsRemovalForMediaCleanup(account, parent))
        } finally {
            check(directory.setExecutable(true, true))
        }
    }
}
