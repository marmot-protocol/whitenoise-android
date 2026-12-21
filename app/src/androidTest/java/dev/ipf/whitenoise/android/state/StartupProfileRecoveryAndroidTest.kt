package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.diagnostics.StartupDiagnostics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.file.Files

/** Reopens two disposable native profiles with an account-scoped recovery result at the FFI boundary. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class StartupProfileRecoveryAndroidTest {
    /** Persists two native identities and restores the one that reports recovery required. */
    @Test
    fun recoveryOfTheRestoredProfileOpensTheHealthyNativeProfile() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            MarmotAndroid.initialize(context)
            val root = Files.createTempDirectory(context.cacheDir.toPath(), "profile-recovery-").toFile()
            try {
                LoopbackNostrRelay().use { relay ->
                    withTimeout(60_000L) {
                        val relays = listOf(relay.url)
                        val profiles =
                            withContext(Dispatchers.IO) {
                                val seed = openFixtureRuntime(root.path, relays)
                                try {
                                    seed.start()
                                    seed.createIdentity(relays, relays) to seed.createIdentity(relays, relays)
                                } finally {
                                    withContext(NonCancellable) { seed.shutdownAndClose() }
                                }
                            }
                        assertStartup(context, root.path, root.name, relays, profiles.first, profiles.second)
                    }
                }
            } finally {
                context.deleteSharedPreferences(root.name)
                AvatarImageLoader.resetProfileImageFetcherForTests()
                root.deleteRecursively()
            }
            Unit
        }

    /** Uses one device-local relay for identity publication and the reopened runtime. */
    private fun openFixtureRuntime(
        path: String,
        relays: List<String>,
    ): Marmot =
        Marmot.newWithConfiguration(
            path,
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

    /** Runs production bootstrap against the reopened account store with one blocked FFI result. */
    private suspend fun assertStartup(
        context: Context,
        runtimePath: String,
        preferenceName: String,
        relays: List<String>,
        blocked: AccountSummaryFfi,
        healthy: AccountSummaryFfi,
    ) {
        val native = withContext(Dispatchers.IO) { openFixtureRuntime(runtimePath, relays) }
        val observed =
            object : MarmotInterface by native {
                /** Leaves all native reads intact except the injected recovery result. */
                override fun onboardingRecoveryRequired(accountRef: String): Boolean =
                    accountRef == blocked.label || native.onboardingRecoveryRequired(accountRef)
            }
        val preferences = context.getSharedPreferences(preferenceName, Context.MODE_PRIVATE)
        val app =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(EmptyDraftPersistence),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = blocked.label,
                marmotRuntimeFactory = { AppMarmotRuntime(runtimePath, observed) },
                notificationSubscriber = { SilentNotifications },
                preferences = preferences,
            )
        try {
            app.bootstrap()
            withContext(Dispatchers.Main.immediate) {
                assertEquals(AppPhase.Ready, app.phase)
                assertEquals(healthy.label, app.activeAccountRef)
                assertEquals(healthy.label, preferences.getString("active_account", null))
                assertTrue(app.onboardingRecoveryRequired(blocked.label))
            }
        } finally {
            withContext(NonCancellable) {
                app.stopNotificationListenerForAccountTeardown()
                app.mutationsScope.coroutineContext[Job]?.cancelAndJoin()
                StartupDiagnostics.unbindNative(observed)
                withContext(Dispatchers.IO) { native.shutdownAndClose() }
            }
        }
    }

    private object SilentNotifications : AppNotificationSubscription {
        /** Keeps the receiver subscribed without introducing unrelated notification work. */
        override suspend fun next(): Nothing = awaitCancellation()

        /** The listener coroutine owns cancellation in this fixture. */
        override fun close() = Unit
    }

    private object EmptyDraftPersistence : DraftPersistence {
        /** Startup begins without any persisted drafts. */
        override fun read(): Map<String, String> = emptyMap()

        /** The startup fixture has no draft writes to retain. */
        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }
}
