package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.RelayEndpointClassificationFfi
import dev.ipf.marmotkit.RelayEndpointPolicyFfi
import dev.ipf.marmotkit.RelayListFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.DirectNetworkPolicyRule
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardKind
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardModel
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardState
import dev.ipf.whitenoise.android.ui.conversation.nostr.PublicEventAuthorRefreshThrottle
import dev.ipf.whitenoise.android.ui.conversation.nostr.refreshPublicEventCardAuthor
import dev.ipf.whitenoise.android.ui.profile.profilePortTestMetadata
import dev.ipf.whitenoise.android.ui.profile.profilePortTestState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/** Which relays a profile refresh asks, against an engine that fails a lookup the way MarmotKit does. */
@RunWith(RobolectricTestRunner::class)
class ProfileLookupRelaysTest {
    @get:Rule
    val directNetworkPolicyRule = DirectNetworkPolicyRule()

    private val lookups = CopyOnWriteArrayList<List<String>>()

    /** An ordinary list is asked whole, bootstrap relays first and each relay once, in a single lookup. */
    @Test
    fun aRefreshAsksBootstrapAndActiveAccountRelaysWithoutDuplicates() {
        val own = listOf("wss://relay.damus.io", MarmotClient.bootstrapRelays.first(), "wss://nos.lol")

        assertEquals("Person", refreshedName(own))
        assertEquals(listOf(MarmotClient.bootstrapRelays + "wss://relay.damus.io" + "wss://nos.lol"), lookups)
    }

    /** One relay MarmotKit refuses is left out, so the others still find the profile. */
    @Test
    fun aRefusedRelayDoesNotStopTheProfileRefresh() {
        assertEquals("Person", refreshedName(listOf("wss://relay.damus.io", REFUSED, "wss://nos.lol")))
        assertEquals(listOf(MarmotClient.bootstrapRelays + "wss://relay.damus.io" + "wss://nos.lol"), lookups)
    }

    /** A list over MarmotKit's limit is asked up to that limit, still in one lookup. */
    @Test
    fun aLongRelayListIsAskedUpToTheLimitInOneLookup() {
        val own = (1..30).map { "wss://relay$it.example" }

        assertEquals("Person", refreshedName(own))
        assertEquals(listOf((MarmotClient.bootstrapRelays + own).take(LIMIT)), lookups)
    }

    /** An event card's author refresh leaves a refused relay out before it picks its few relays. */
    @Test
    fun aRefusedRelayDoesNotStopAnEventCardAuthorRefresh() {
        // Public address literals, like the refused relay, so the card's own host check passes them all without DNS.
        val allowed = listOf("wss://1.1.1.1", "wss://8.8.8.8", "wss://9.9.9.9", "wss://8.8.4.4")
        val card = NostrEventCardModel(NostrEventCardKind.Note, "event", PERSON, 1L, 1, title = null, summary = null)

        val refreshed =
            runBlocking {
                app(listOf(REFUSED) + allowed)
                    .refreshPublicEventCardAuthor(NostrEventCardState.Loaded(card), PublicEventAuthorRefreshThrottle())
            }

        assertEquals("Person", refreshed.card.authorMetadata?.displayName)
        assertEquals(listOf(allowed), lookups)
    }

    /** The name the app holds for [PERSON] after one refresh by an account that published [accountRelays]. */
    private fun refreshedName(accountRelays: List<String>): String? {
        val app = app(accountRelays)
        runBlocking { app.refreshProfile(PERSON) }
        return app.profiles.cachedDisplayName(PERSON)
    }

    private fun app(accountRelays: List<String>): WhiteNoiseAppState =
        profilePortTestState(
            ApplicationProvider.getApplicationContext<Context>(),
            "alice",
            ACCOUNT,
            engine(accountRelays),
            marmotIoDispatcher = Dispatchers.Unconfined,
        )

    /** Knows [PERSON] only after a lookup, and fails one that names [REFUSED] or more than [LIMIT] relays. */
    private fun engine(accountRelays: List<String>): MarmotInterface {
        var stored: UserProfileMetadataFfi? = null
        return Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { _, method, args ->
            when (method.name) {
                "accountNip65Relays" -> accountRelays
                "accountRelayLists" ->
                    AccountRelayListsFfi(
                        complete = true,
                        missing = emptyList(),
                        defaultRelays = accountRelays,
                        bootstrapRelays = MarmotClient.bootstrapRelays,
                        nip65 = RelayListFfi(10_002uL, accountRelays),
                        inbox = RelayListFfi(10_050uL, emptyList()),
                    )
                "classifyRelayEndpoints" ->
                    (args!![0] as List<*>).map { relay ->
                        val refused = relay == REFUSED
                        val policy = if (refused) RelayEndpointPolicyFfi.RETIRED else RelayEndpointPolicyFfi.ALLOWED
                        RelayEndpointClassificationFfi(relay as String, relay, policy)
                    }
                "refreshProfile" -> {
                    val relays = (args!![1] as List<*>).map { it as String }
                    check(REFUSED !in relays && relays.size <= LIMIT) { "directory fetch: refused" }
                    lookups += relays
                    profilePortTestMetadata("Person").also { stored = it }
                }
                "userProfile" -> stored
                "displayName" -> stored?.displayName
                "npub" -> null
                "toString" -> "ProfileLookupTestEngine"
                else -> error("Unexpected native call ${method.name}")
            }
        } as MarmotInterface
    }

    private companion object {
        const val ACCOUNT = "0101010101010101010101010101010101010101010101010101010101010101"
        const val PERSON = "0202020202020202020202020202020202020202020202020202020202020202"

        /** A public address the engine refuses, so only its answer and never a failed DNS lookup can drop it. */
        const val REFUSED = "wss://149.112.112.112"
        const val LIMIT = 16
    }
}
