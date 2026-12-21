package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MissingRelayListKindFfi
import dev.ipf.marmotkit.RelayEndpointClassificationFfi
import dev.ipf.marmotkit.RelayEndpointPolicyFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.relayListRefreshBatches
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy

/**
 * Refresh published lists reads the account’s relay lists from relays without writing new lists (#3818).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1600dp-mdpi")
class RelaysScreenRefreshTest {
    @get:Rule
    val compose = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val fetches = mutableListOf<Pair<String, List<String>>>()

    /** Refresh finds an Inbox list the device had never seen. */
    @Test fun refreshFindsAnInboxListPublishedElsewhere() {
        show { relayLists(nip65 = listOf(POST), inbox = listOf(INBOX)) }
        awaitTag(REFRESH)
        compose.onNodeWithTag(PUBLISH).assertDoesNotExist()
        compose.onNodeWithTag(REFRESH).performClick()
        awaitCondition {
            compose.onAllNodesWithText(app.getString(R.string.relay_list_published)).fetchSemanticsNodes().size == 2
        }
        compose.onNodeWithTag(PUBLISH).assertDoesNotExist()
        compose.onAllNodesWithText(app.getString(R.string.relay_list_published)).assertCountEquals(2)
        assertEquals(listOf(ACCOUNT_ID to MarmotClient.discoveryRelays + POST), fetches)
    }

    /** A failed fetch keeps the cached status and says so, and Retry fetches from the relays again. */
    @Test fun failedRefreshKeepsTheLastKnownStatusAndRetryFetchesAgain() {
        show { error("relays did not answer") }
        awaitTag(REFRESH)
        compose.onNodeWithTag(PUBLISH).assertDoesNotExist()
        compose.onNodeWithTag(REFRESH).performClick()
        awaitTag(RETRY)
        compose.onNodeWithText(app.getString(R.string.relay_list_refresh_failed)).assertExists()
        compose.onNodeWithText(app.getString(R.string.relay_list_missing)).assertExists()
        compose.onNodeWithTag(RETRY).performClick()
        awaitCondition { fetches.size == 2 }
    }

    /** An empty lookup keeps Inbox unverified and offers no automatic publication. */
    @Test fun refreshWithoutAnInboxRecordNeverOffersPublication() {
        show { relayLists(nip65 = listOf(POST), inbox = emptyList(), missing = listOf(MissingRelayListKindFfi.INBOX)) }
        awaitTag(REFRESH)
        compose.onNodeWithTag(REFRESH).performClick()
        awaitCondition { fetches.size == 1 }
        awaitTag(REFRESH)
        compose.onNodeWithTag(REFRESH).assertIsEnabled()
        compose.onNodeWithText(app.getString(R.string.relay_list_missing)).assertExists()
        compose.onNodeWithTag(PUBLISH).assertDoesNotExist()
    }

    /** More relays than MarmotKit takes in one fetch are asked in batches, and the last batch's status is shown. */
    @Test fun refreshAsksMoreThanSixteenRelaysInBatches() {
        val cached = (1..10).map { "wss://write$it.example.com" }
        show(cachedNip65 = cached) { relayLists(nip65 = cached, inbox = listOf(INBOX)) }
        awaitTag(REFRESH)
        compose.onNodeWithTag(PUBLISH).assertDoesNotExist()
        compose.onNodeWithTag(REFRESH).performClick()
        awaitCondition {
            compose.onAllNodesWithText(app.getString(R.string.relay_list_published)).fetchSemanticsNodes().size == 2
        }
        compose.onNodeWithTag(PUBLISH).assertDoesNotExist()
        val asked = MarmotClient.discoveryRelays + cached
        assertEquals(listOf(asked.take(BATCH), asked.drop(BATCH)), fetches.map { it.second })
    }

    /**
     * A batch holds each relay MarmotKit allows once, in its spelling, even one the app's publish check refuses, and
     * leaves out the ones MarmotKit would refuse.
     */
    @Test fun refreshBatchesKeepAllowedRelaysOnceAndSplitAtSixteen() {
        val allowed = (1..BATCH + 1).map { "wss://relay$it.example.com" }
        val classified =
            allowed.map { classification(it) } +
                listOf(
                    classification(" ${allowed.first()} ", normalized = allowed.first()),
                    classification(CUSTOM_PORT),
                    classification(LEGACY, policy = RelayEndpointPolicyFfi.UNSAFE),
                    classification("wss://retired.example.com", policy = RelayEndpointPolicyFfi.RETIRED),
                    classification("not a relay", normalized = null, policy = RelayEndpointPolicyFfi.INVALID),
                )
        assertEquals(
            listOf(allowed.take(BATCH), allowed.drop(BATCH) + CUSTOM_PORT),
            relayListRefreshBatches(classified),
        )
    }

    /**
     * Shows the Relays screen for an account whose cache holds [cachedNip65] and no Inbox list; [fetched] answers each
     * refresh.
     */
    private fun show(
        cachedNip65: List<String> = listOf(POST, LEGACY),
        fetched: () -> AccountRelayListsFfi,
    ) {
        val appState =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore.forContext(app),
                accountIdHexResolver = { ACCOUNT_ID },
                accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_ID)),
                activeAccountRef = ACCOUNT_REF,
                initialMarmotRuntime = AppMarmotRuntime("relays-refresh-test", native(cachedNip65, fetched)),
                marmotIoDispatcher = Dispatchers.Unconfined,
            )
        compose.setContent { WhiteNoiseTheme(darkTheme = false) { RelaysScreen(appState = appState, onBack = {}) } }
    }

    /**
     * A MarmotKit fake whose cache holds [cachedNip65] and no Inbox list, which refuses plaintext relays, and whose
     * relay fetches are recorded and answered by [fetched].
     */
    private fun native(
        cachedNip65: List<String>,
        fetched: () -> AccountRelayListsFfi,
    ): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            val args = arguments.orEmpty()
            when (method.name) {
                "accountRelayLists" -> relayLists(cachedNip65, emptyList(), listOf(MissingRelayListKindFfi.INBOX))
                "classifyRelayEndpoints" -> {
                    @Suppress("UNCHECKED_CAST")
                    val endpoints = args[0] as List<String>
                    endpoints.map { classification(it, policy = policyOf(it)) }
                }
                "refreshUserRelayLists" -> {
                    @Suppress("UNCHECKED_CAST")
                    fetches += args[0] as String to args[1] as List<String>
                    fetched()
                }
                "toString" -> "RelaysRefreshFake"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args.firstOrNull()
                else -> error("unexpected native call ${method.name}")
            }
        } as MarmotInterface

    /** Waits for the node tagged [tag] while the mutation scope processes main-looper work. */
    private fun awaitTag(tag: String) {
        awaitCondition {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** Waits for [condition], idling the main looper so work posted back from the mutation scope can finish. */
    private fun awaitCondition(condition: () -> Boolean) =
        compose.waitUntil(WAIT_MILLIS) {
            ShadowLooper.idleMainLooper()
            condition()
        }

    /** MarmotKit's verdict on [endpoint], which it spells as [normalized]. */
    private fun classification(
        endpoint: String,
        normalized: String? = endpoint,
        policy: RelayEndpointPolicyFfi = RelayEndpointPolicyFfi.ALLOWED,
    ) = RelayEndpointClassificationFfi(endpoint, normalized, policy)

    private companion object {
        const val ACCOUNT_REF = "relays-account"
        val ACCOUNT_ID = "a1".repeat(32)
        const val POST = "wss://post.example.com"
        const val INBOX = "wss://inbox.example.com"
        const val CUSTOM_PORT = "wss://relay.example.com:7777"
        const val LEGACY = "ws://legacy.example.com"
        const val BATCH = 16

        /** The fake's verdict: plaintext relays are refused, everything else is allowed. */
        fun policyOf(url: String) =
            when {
                url.startsWith("ws://") -> RelayEndpointPolicyFfi.UNSAFE
                else -> RelayEndpointPolicyFfi.ALLOWED
            }

        const val PUBLISH = "relay.publication.publish"
        const val REFRESH = "relay.publication.refresh"
        const val RETRY = "relay.publication.retry"
        const val WAIT_MILLIS = 5_000L
    }
}
