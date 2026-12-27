package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.RelayEndpointClassificationFfi
import dev.ipf.marmotkit.RelayEndpointPolicyFfi
import dev.ipf.whitenoise.android.core.DirectNetworkPolicyRule
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.profile.profilePortTestMetadata
import dev.ipf.whitenoise.android.ui.profile.profilePortTestState
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A profile refresh stays with the account that requested it, also when it starts after an account switch. */
@RunWith(RobolectricTestRunner::class)
class ProfileRefreshOwnerTest {
    @get:Rule
    val directNetworkPolicyRule = DirectNetworkPolicyRule()

    private val lookups = CopyOnWriteArrayList<Pair<String, List<String>>>()
    private val relayReads = CopyOnWriteArrayList<String>()
    private val heldLookup = CountDownLatch(1)
    private val heldRelayRead = CountDownLatch(1)
    private var holdRelayReads = false
    private val app =
        profilePortTestState(
            ApplicationProvider.getApplicationContext<Context>(),
            ALICE,
            "01".repeat(32),
            engine(),
            additionalAccounts = listOf(UiOtherFixtures.account(BOB, "02".repeat(32))),
            marmotIoDispatcher = Dispatchers.IO,
        )

    /** Lets every held call end. */
    @After
    fun tearDown() {
        heldLookup.countDown()
        heldRelayRead.countDown()
    }

    /** A lookup that waited for its turn across a switch asks no relay, and does not stop the new account's own. */
    @Test
    fun aQueuedLookupAsksNothingAfterASwitch() {
        app.requestProfiles(BUSY)
        await { lookups.size == BUSY.size }
        app.requestProfiles(listOf(ALICES_CONTACT, SHARED_CONTACT))
        switchToBob()
        app.requestProfile(SHARED_CONTACT)
        heldLookup.countDown()
        await { lookups.any { it.first == SHARED_CONTACT } }
        settle()
        assertTrue("$lookups", lookups.none { it.first == ALICES_CONTACT })
        val shared = lookups.single { it.first == SHARED_CONTACT }.second
        assertTrue("$shared", relayOf(BOB) in shared && relayOf(ALICE) !in shared)
    }

    /** A switch while the requesting account's relays are read stops the lookup before anything is sent. */
    @Test
    fun aSwitchDuringTheRelayReadStopsTheLookup() {
        holdRelayReads = true
        app.requestProfile(ALICES_CONTACT)
        await { relayReads.isNotEmpty() }
        switchToBob()
        heldRelayRead.countDown()
        settle()
        assertEquals("the requesting account's relays were read", listOf(ALICE), relayReads.toList())
        assertEquals(emptyList<Any>(), lookups.toList())
        app.requestProfile(ALICES_CONTACT)
        await { lookups.isNotEmpty() }
        assertTrue("$lookups", relayOf(BOB) in lookups.single().second)
    }

    /** Clears the account caches and activates the other account, in the order of an account switch. */
    private fun switchToBob() {
        app.clearCrossAccountCachesForTest()
        app.replaceActiveAccountForTest(BOB)
    }

    /** Lets wrongly started work reach the engine. */
    private fun settle() =
        repeat(SETTLE_ROUNDS) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(POLL_MILLIS)
        }

    /** Runs the main looper until [condition] holds. */
    private fun await(condition: () -> Boolean) {
        repeat(AWAIT_ROUNDS) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(POLL_MILLIS)
        }
        assertTrue("condition did not hold: $lookups", condition())
    }

    /** Records each lookup with its relays, and holds those of [BUSY] until [heldLookup] opens. */
    private fun engine(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "accountNip65Relays" -> {
                    relayReads += args!![0] as String
                    if (holdRelayReads) heldRelayRead.await(HOLD_SECONDS, TimeUnit.SECONDS)
                    listOf(relayOf(args[0] as String))
                }
                "classifyRelayEndpoints" ->
                    (args!![0] as List<*>).map { relay ->
                        RelayEndpointClassificationFfi(relay as String, relay, RelayEndpointPolicyFfi.ALLOWED)
                    }
                "refreshProfile" -> {
                    lookups += args!![0] as String to (args[1] as List<*>).map { it as String }
                    if (args[0] in BUSY) heldLookup.await(HOLD_SECONDS, TimeUnit.SECONDS)
                    profilePortTestMetadata("Person")
                }
                "userProfile", "displayName", "npub" -> null
                "defaultProfilePseudonym" -> "Quiet Otter"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "ProfileOwnerTestEngine"
                else -> error("Unexpected native call ${method.name}")
            }
        } as MarmotInterface

    private companion object {
        const val ALICE = "alice"
        const val BOB = "bob"
        const val HOLD_SECONDS = 30L
        const val POLL_MILLIS = 10L
        const val AWAIT_ROUNDS = 500
        const val SETTLE_ROUNDS = 20
        val ALICES_CONTACT = "aa".repeat(32)
        val SHARED_CONTACT = "bb".repeat(32)

        /** As many people as the app looks up at once. */
        val BUSY = (1..6).map { "c$it".repeat(32) }

        /** The one relay [account] published. */
        fun relayOf(account: String) = "wss://$account.example"
    }
}
