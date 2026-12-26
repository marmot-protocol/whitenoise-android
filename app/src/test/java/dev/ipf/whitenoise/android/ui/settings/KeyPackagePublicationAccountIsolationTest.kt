package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.material3.Surface
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountKeyPackageInventoryEntryFfi
import dev.ipf.marmotkit.AccountKeyPackageRelayEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.publishNewKeyPackage
import dev.ipf.whitenoise.android.state.republishKeyPackage
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Verifies that key-package publish and republish operations carry their initiating account and handoff
 * generation so an account switch suppresses both stale feedback and cross-account network refreshes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h800dp-mdpi")
class KeyPackagePublicationAccountIsolationTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Switching accounts while publishing a new key package suppresses stale notices on success and failure. */
    @Test
    fun publishNewKeyPackageSuppressesStaleNoticesAfterAccountSwitch() =
        runBlocking {
            for (fail in listOf(false, true)) {
                verifyStateMutationIsolation(republish = false, fail = fail)
            }
        }

    /** Switching accounts while republishing a key package suppresses stale notices on success and failure. */
    @Test
    fun republishKeyPackageSuppressesStaleNoticesAfterAccountSwitch() =
        runBlocking {
            for (fail in listOf(false, true)) {
                verifyStateMutationIsolation(republish = true, fail = fail)
            }
        }

    /** Completing publish-new successfully after switching accounts never refreshes the replacement account. */
    @Test
    fun publishNewSuccessAfterAccountSwitchDoesNotTriggerNetworkRefreshForReplacementAccount() {
        verifyScreenPublicationIsolation(republish = false, fail = false)
    }

    /** Completing publish-new with failure after switching accounts never refreshes the replacement account. */
    @Test
    fun publishNewFailureAfterAccountSwitchDoesNotTriggerNetworkRefreshForReplacementAccount() {
        verifyScreenPublicationIsolation(republish = false, fail = true)
    }

    /** Completing republish successfully after switching accounts never refreshes the replacement account. */
    @Test
    fun republishSuccessAfterAccountSwitchDoesNotTriggerNetworkRefreshForReplacementAccount() {
        verifyScreenPublicationIsolation(republish = true, fail = false)
    }

    /** Completing republish with failure after switching accounts never refreshes the replacement account. */
    @Test
    fun republishFailureAfterAccountSwitchDoesNotTriggerNetworkRefreshForReplacementAccount() {
        verifyScreenPublicationIsolation(republish = true, fail = true)
    }

    private suspend fun verifyStateMutationIsolation(
        republish: Boolean,
        fail: Boolean,
    ) = coroutineScope {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val state =
            keyPackageAppState(
                onPublishNew = {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    if (fail) error("publish failed")
                },
                onRepublish = {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    if (fail) error("republish failed")
                },
            )
        val mutation =
            async(Dispatchers.Default) {
                if (republish) state.republishKeyPackage(ACCOUNT_A) else state.publishNewKeyPackage(ACCOUNT_A)
            }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        state.accountSession.handoff.beginRequest(ACCOUNT_B)
        state.switchMediaSessionForTest(ACCOUNT_B)
        release.countDown()
        assertFalse(mutation.await())
        assertNull("stale key-package notice must not appear for replacement account", state.transientNotice)
        assertNull("stale key-package error must not appear for replacement account", state.toast)
    }

    private fun verifyScreenPublicationIsolation(
        republish: Boolean,
        fail: Boolean,
    ) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val networkRefreshes = Collections.synchronizedList(mutableListOf<String>())
        val relayHistoryRefreshes = Collections.synchronizedList(mutableListOf<String>())
        val state =
            keyPackageAppState(
                onPublishNew = {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    if (fail) error("publish failed")
                },
                onRepublish = {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    if (fail) error("republish failed")
                },
            )
        renderKeyPackagesScreen(state, networkRefreshes, relayHistoryRefreshes)
        val mutationJob = state.mutationsScope.coroutineContext.job
        val beforeJobs = mutationJob.children.toSet()
        triggerPublicationAction(republish)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val launched = mutationJob.children.toSet() - beforeJobs
        assertTrue("expected an active mutation job for key-package publication", launched.isNotEmpty())
        composeRule.runOnIdle {
            state.accountSession.handoff.beginRequest(ACCOUNT_B)
            state.switchMediaSessionForTest(ACCOUNT_B)
        }
        composeRule.waitForIdle()
        release.countDown()
        composeRule.waitUntil(5_000L) {
            ShadowLooper.idleMainLooper()
            launched.none { it.isActive }
        }
        composeRule.waitForIdle()
        assertEquals(emptyList<String>(), networkRefreshes)
        assertEquals(emptyList<String>(), relayHistoryRefreshes)
        assertNull(state.transientNotice)
        assertNull(state.toast)
    }

    private fun renderKeyPackagesScreen(
        state: WhiteNoiseAppState,
        networkRefreshes: MutableList<String>,
        relayHistoryRefreshes: MutableList<String>,
    ) {
        composeRule.setUiOtherContent {
            Surface {
                KeyPackagesScreen(
                    appState = state,
                    onBack = {},
                    loadKeyPackages = { refresh ->
                        if (refresh) networkRefreshes += state.activeAccountRef.orEmpty()
                        emptyList<AccountKeyPackageInventoryEntryFfi>()
                    },
                    deleteKeyPackage = { _, _, _ -> false },
                    loadRelayEvents = { refresh ->
                        if (refresh) relayHistoryRefreshes += state.activeAccountRef.orEmpty()
                        emptyList<AccountKeyPackageRelayEventFfi>()
                    },
                )
            }
        }
        composeRule.waitForIdle()
    }

    /** Both buttons stay disabled until the screen's first load ends, and `waitForIdle` does not cover its IO read. */
    private fun triggerPublicationAction(republish: Boolean) {
        val button =
            if (republish) hasText(context.getString(R.string.republish)) else hasTestTag("key_packages.publish")
        composeRule.waitUntil(5_000L) {
            ShadowLooper.idleMainLooper()
            composeRule.onAllNodes(button and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(button).performScrollTo().performClick()
    }

    private fun keyPackageAppState(
        onPublishNew: () -> Unit,
        onRepublish: () -> Unit,
    ): WhiteNoiseAppState {
        val native =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name.substringBefore('-')) {
                    "publishNewKeyPackage" -> {
                        onPublishNew()
                        1uL
                    }
                    "republishKeyPackage" -> {
                        onRepublish()
                        1uL
                    }
                    "toString" -> "KeyPackageIsolationMarmotFake"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> error("Unexpected native call: ${method.name}")
                }
            } as MarmotInterface
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts =
                listOf(
                    UiOtherFixtures.account(ACCOUNT_A, "11".repeat(32)),
                    UiOtherFixtures.account(ACCOUNT_B, "22".repeat(32)),
                ),
            activeAccountRef = ACCOUNT_A,
            initialMarmotRuntime = AppMarmotRuntime("key-package-isolation-test", native),
        )
    }

    private companion object {
        const val ACCOUNT_A = "alice"
        const val ACCOUNT_B = "bob"
    }
}
