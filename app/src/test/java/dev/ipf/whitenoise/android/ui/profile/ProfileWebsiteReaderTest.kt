package dev.ipf.whitenoise.android.ui.profile

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** The actual app-state reader must respect sign-out before entering native dispatch. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProfileWebsiteReaderTest {
    /** A signed-out app never dispatches a website read to its still-available native runtime. */
    @Test
    fun signedOutAppSkipsNativeRead() =
        runTest {
            val reads = mutableListOf<String>()
            val app = websiteState(null, reads, StandardTestDispatcher(testScheduler))
            try {
                assertNull(app.activeAccountRef)
                assertNull(app.readProfileWebsite("alice"))
                assertEquals(emptyList<String>(), reads)
            } finally {
                app.mutationsScope.cancel()
            }
        }

    /** An active account reads and canonicalizes cached metadata through the actual native dispatch boundary. */
    @Test
    fun activeAccountReadsCachedWebsite() =
        runTest {
            val reads = mutableListOf<String>()
            val app = websiteState("self", reads, StandardTestDispatcher(testScheduler))
            try {
                assertEquals(
                    ProfileWebsite("https://example.com/a", "https://example.com"),
                    app.readProfileWebsite("alice"),
                )
                assertEquals(listOf("alice"), reads)
            } finally {
                app.mutationsScope.cancel()
            }
        }

    /** Builds a real app state with an explicit initial account and a deterministic native dispatcher. */
    private fun websiteState(
        account: String?,
        reads: MutableList<String>,
        dispatcher: CoroutineDispatcher,
    ): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { it },
            accounts = emptyList(),
            activeAccountRef = account,
            initialMarmotRuntime = AppMarmotRuntime("website-reader-test", websiteRuntime(reads)),
            marmotIoDispatcher = dispatcher,
        )

    /** Records calls at the native boundary and returns synthetic cached metadata without network work. */
    private fun websiteRuntime(reads: MutableList<String>): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "userProfileWebsite" -> {
                    reads += args!![0] as String
                    "HTTPS://EXAMPLE.COM/a"
                }
                "toString" -> "WebsiteReaderRuntime"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> error("Unexpected native call: ${method.name}")
            }
        } as MarmotInterface
}
