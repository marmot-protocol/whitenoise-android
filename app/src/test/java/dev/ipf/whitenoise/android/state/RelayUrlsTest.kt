package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.RelayEndpointClassificationFfi
import dev.ipf.marmotkit.RelayEndpointPolicyFfi
import dev.ipf.whitenoise.android.core.MarmotClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class RelayUrlsTest {
    private fun assertAcceptable(
        expected: Boolean,
        vararg urls: String,
    ) = urls.forEach { assertEquals(it, expected, isAcceptableRelayUrl(it)) }

    private fun assertAttention(
        expected: RelayAddressAttention,
        vararg urls: String,
    ) = urls.forEach { assertEquals(it, expected, relayAddressAttention(it)) }

    @Test
    fun normalizeRelayUrlsTrimsDropsInvalidAndDeduplicates() {
        val raw =
            listOf(
                "  wss://relay.example  ",
                "",
                "wss://relay.example",
                "WSS://relay.example",
                "wss://пример.рф",
                "wss://xn--e1afmkfd.xn--p1ai",
                " ws://localhost:7777 ",
                "https://relay.example",
                "wss://",
                "wss://?bad",
                "wss://user:pass@relay.example",
            )
        assertEquals(listOf("wss://relay.example", "wss://xn--e1afmkfd.xn--p1ai"), normalizeRelayUrls(raw))
    }

    @Test
    fun relayUrlValidationRequiresSecureWebsocketWithHost() {
        assertAcceptable(
            true,
            "wss://relay.example",
            "WSS://relay.example",
            " wss://relay.example/path ",
            "wss://relay.example:443",
            "wss://пример.рф",
        )
        assertAcceptable(
            false,
            "ws://relay.example",
            "https://relay.example",
            "wss://",
            "wss://?bad",
            "wss://user:pass@relay.example",
            "wss://bad host.example",
            "not a url",
            "wss://relay.example:7777",
            "wss://relay.example:8443",
        )
    }

    @Test
    fun relayUrlValidationRejectsNonStandardPortsWithoutDns() {
        assertEquals(emptyList<String>(), normalizeRelayUrls(listOf("wss://relay.example:7777")))
    }

    @Test
    fun relayUrlValidationAllowsWhiteNoiseAndExternalPublicHosts() {
        assertAcceptable(true, US_RELAY, EU_RELAY, "wss://relay.example")
        assertEquals(listOf("wss://relay.example"), normalizeRelayUrls(listOf("wss://relay.example")))
    }

    @Test
    fun relayUrlValidationDistinguishesValidExternalHostFromInvalidUrl() {
        assertEquals(RelayUrlValidationResult.Invalid, relayUrlValidationResult("https://relay.example"))
        assertEquals(RelayUrlValidationResult.Acceptable, relayUrlValidationResult("wss://relay.example"))
    }

    @Test
    fun additionPreservesImportedExternalRelaysWhenAppendingWhiteNoiseRelay() {
        val expected = RelayListEditPlan(listOf(EXT, US_RELAY), requiredRelay = US_RELAY)
        assertEquals(expected, relayListAfterAddition(listOf(EXT), US_RELAY))
    }

    @Test
    fun additionAcceptsExternalRelayAndPreservesWhiteNoiseRelay() {
        val expected = RelayListEditPlan(listOf(US_RELAY, EXT), requiredRelay = EXT)
        assertEquals(expected, relayListAfterAddition(listOf(US_RELAY), EXT))
    }

    @Test
    fun removalPreservesUnselectedImportedExternalRelays() {
        val expected = RelayListEditPlan(listOf(US_RELAY, EXT_TWO))
        assertEquals(expected, relayListAfterRemoval(listOf(US_RELAY, EXT_ONE, EXT_TWO), EXT_ONE))
    }

    @Test
    fun removalKeepsRemainingExternalRelayWithoutReplacingItWithDefaults() {
        assertEquals(RelayListEditPlan(listOf(EXT_TWO)), relayListAfterRemoval(listOf(EXT_ONE, EXT_TWO), EXT_ONE))
    }

    @Test
    fun removalFallsBackToWhiteNoiseRelaysWhenNoRelayRemains() {
        assertEquals(RelayListEditPlan(MarmotClient.bootstrapRelays), relayListAfterRemoval(listOf(EXT_ONE), EXT_ONE))
    }

    @Test
    fun externalRelayKeepsWhiteNoiseRelayRemovable() {
        val relays = listOf(US_RELAY, EXT)
        assertTrue(canRemoveRelay(relays, US_RELAY))
        assertTrue(canRemoveRelay(relays, EXT))
        assertFalse(canRemoveRelay(listOf(US_RELAY), US_RELAY))
    }

    @Test
    fun publishClassificationPreservesAllowedExternalRelaysAndDropsUnsafeImports() {
        val plan = RelayListEditPlan(listOf(EXT, "wss://retired.example", US_RELAY), requiredRelay = US_RELAY)
        val classifications =
            listOf(
                classified(EXT, RelayEndpointPolicyFfi.ALLOWED),
                classified("wss://retired.example", RelayEndpointPolicyFfi.RETIRED),
                classified(US_RELAY, RelayEndpointPolicyFfi.ALLOWED),
            )
        assertEquals(listOf(EXT, US_RELAY), allowedRelayUrlsForPublish(plan, classifications))
    }

    @Test
    fun publishClassificationRejectsNewRelayThatMarmotKitBlocks() {
        val newRelay = "wss://unsafe.example"
        val plan = RelayListEditPlan(listOf(EXT, newRelay), requiredRelay = newRelay)
        val classifications =
            listOf(classified(EXT, RelayEndpointPolicyFfi.ALLOWED), classified(newRelay, RelayEndpointPolicyFfi.UNSAFE))
        assertEquals(null, allowedRelayUrlsForPublish(plan, classifications))
    }

    @Test
    fun publishClassificationAcceptsMarmotKitTrailingSlashNormalization() {
        val plan = RelayListEditPlan(listOf(EXT), requiredRelay = EXT)
        val classifications = listOf(classified(EXT, RelayEndpointPolicyFfi.ALLOWED, normalizedEndpoint = "$EXT/"))
        assertEquals(listOf("$EXT/"), allowedRelayUrlsForPublish(plan, classifications))
    }

    @Test
    fun relayUrlValidationRejectsPrivateAndLoopbackHosts() {
        assertAcceptable(
            false,
            "wss://[::1]:7777",
            "wss://127.0.0.1",
            "wss://10.0.0.1:7777",
            "wss://192.168.1.1",
            "wss://172.16.5.5",
            "wss://169.254.0.1",
            "wss://localhost:7777",
        )
        assertEquals(emptyList<String>(), normalizeRelayUrls(listOf("wss://127.0.0.1", "wss://[::1]:7777")))
    }

    @Test
    fun relayUrlResolveTimeCheckRejectsPrivateResolvedAddresses() =
        assertResolveCheck("wss://rebind.example", RelayResolveTimeCheckResult.Blocked, false) {
            arrayOf(ipv4(127, 0, 0, 1))
        }

    @Test
    fun relayUrlResolveTimeCheckReportsDnsFailures() {
        assertResolveCheck("wss://relay.example", RelayResolveTimeCheckResult.Unavailable, false) { null }
    }

    @Test
    fun relayUrlResolveTimeCheckAcceptsPublicResolvedAddresses() =
        assertResolveCheck("wss://relay.example", RelayResolveTimeCheckResult.Passed, true) {
            arrayOf(ipv4(8, 8, 8, 8))
        }

    @Test
    fun relayUrlResolveTimeCheckLeavesCheapValidationSynchronous() {
        assertTrue(isAcceptableRelayUrl("wss://rebind.example"))
        assertFalse(relayUrlPassesResolveTimeCheck("wss://rebind.example") { arrayOf(ipv4(127, 0, 0, 1)) })
    }

    @Test
    fun requiredRelayResolveTimeCheckChecksOnlyNewAddition() {
        val resolvedHosts = mutableListOf<String>()
        val resolver: RelayHostResolver = { host -> arrayOf(ipv4(8, 8, 8, 8)).also { resolvedHosts += host } }
        val added = "wss://new-relay.example"
        val plan = RelayListEditPlan(listOf("wss://unreachable-import.example", added), added)
        assertEquals(RelayResolveTimeCheckResult.Passed, requiredRelayResolveTimeCheckResult(plan, resolver))
        assertEquals(listOf("new-relay.example"), resolvedHosts)
    }

    @Test
    fun requiredRelayResolveTimeCheckRejectsPrivateNewAddition() {
        val plan = RelayListEditPlan(listOf("wss://existing.example", "wss://rebind.example"), "wss://rebind.example")
        val actual = requiredRelayResolveTimeCheckResult(plan) { arrayOf(ipv4(127, 0, 0, 1)) }
        assertEquals(RelayResolveTimeCheckResult.Blocked, actual)
    }

    @Test
    fun requiredRelayResolveTimeCheckSkipsRemovalPlan() {
        var resolveCalls = 0
        val plan = RelayListEditPlan(listOf("wss://unreachable-import.example"))
        val actual = requiredRelayResolveTimeCheckResult(plan) { null.also { resolveCalls++ } }
        assertEquals(RelayResolveTimeCheckResult.Passed, actual)
        assertEquals(0, resolveCalls)
    }

    @Test
    fun bootstrapRelaysSatisfyRelayUrlValidation() {
        assertEquals(emptyList<String>(), MarmotClient.bootstrapRelays.filterNot { isAcceptableRelayUrl(it) })
    }

    @Test
    fun accountRelaysAddGeneralPurposeRelaysToTheBootstrapSet() {
        val extras = listOf("wss://nos.lol", "wss://relay.primal.net", "wss://whitenoise.nostrdev.com")
        assertEquals(listOf(US_RELAY, EU_RELAY) + extras, MarmotClient.accountRelays)
        assertEquals(emptyList<String>(), MarmotClient.accountRelays.filterNot { isAcceptableRelayUrl(it) })
    }

    @Test
    fun bootstrapRelaysUseOnlyWhiteNoiseRegionalRelays() {
        assertEquals(listOf(US_RELAY, EU_RELAY), MarmotClient.bootstrapRelays)
    }

    @Test
    fun accountRelayListsExposeOnlyNip65AndInboxKinds() {
        assertEquals(listOf(RelayListKind.Nip65, RelayListKind.Inbox), RelayListKind.entries.toList())
    }

    @Test
    fun validOnionHostIsClassifiedAsNeedingTorNotInsecure() =
        assertAttention(
            RelayAddressAttention.OnionRequiresTor,
            "ws://$ONION_V3.onion",
            "WS://${ONION_V3.uppercase()}.ONION/",
            "ws://$ONION_V3.onion:8080/nostr?x=1",
            "wss://$ONION_V3.onion",
            "ws://relay.$ONION_V3.onion.",
        )

    @Test
    fun clearnetWebsocketKeepsInsecureTransportWarning() {
        val insecure = RelayAddressAttention.InsecureTransport
        assertAttention(insecure, "ws://relay.example.com", " ws://relay.example.com:7777/x ")
        assertAttention(RelayAddressAttention.None, "wss://relay.example.com", US_RELAY)
    }

    @Test
    fun deceptiveOnionSubstringsAreClassifiedByTheParsedHost() {
        assertAttention(
            RelayAddressAttention.InsecureTransport,
            "ws://$ONION_V3.onion.example",
            "ws://evil.example/$ONION_V3.onion",
            "ws://evil.example/?h=$ONION_V3.onion",
            "ws://evil.example#$ONION_V3.onion",
            "ws://onion",
        )
        assertEquals(RelayAddressAttention.Unusable, relayAddressAttention("ws://$ONION_V3.onion@evil.example"))
        assertEquals(RelayAddressAttention.None, relayAddressAttention("wss://onion.example.com/$ONION_V3.onion"))
        listOf("$ONION_V3.onion.example", "onion", "myonion").forEach { assertFalse(isOnionHost(it)) }
    }

    @Test
    fun anyOnionDomainNeedsTorLikeMdk() {
        assertAttention(
            RelayAddressAttention.OnionRequiresTor,
            "ws://hidden.onion",
            "wss://hidden.onion",
            "wss://Hidden.ONION.",
            "ws://a.b.onion:9000",
        )
        assertTrue(isOnionHost("$ONION_V3.onion"))
        assertTrue(isOnionHost("sub.$ONION_V3.onion."))
    }

    @Test
    fun unsupportedAndMalformedAddressesAreUnusable() =
        assertAttention(
            RelayAddressAttention.Unusable,
            "http://$ONION_V3.onion",
            "ws://localhost:7777",
            "ws://10.0.0.1",
            "wss://relay.example.com:7777",
            "wss://user@relay.example.com",
            "not a url",
            "",
        )

    @Test
    fun onionClassificationDoesNotWidenEditorOrPublishPolicy() {
        val onion = "ws://$ONION_V3.onion"
        assertFalse(isAcceptableRelayUrl(onion))
        assertEquals(emptyList<String>(), normalizeRelayUrls(listOf(onion)))
        val plan = RelayListEditPlan(listOf("wss://relay.example.com", "wss://$ONION_V3.onion"))
        val classifications =
            listOf(
                classified("wss://relay.example.com", RelayEndpointPolicyFfi.ALLOWED),
                classified("wss://$ONION_V3.onion", RelayEndpointPolicyFfi.UNSAFE),
            )
        assertEquals(listOf("wss://relay.example.com"), allowedRelayUrlsForPublish(plan, classifications))
    }

    private fun assertResolveCheck(
        url: String,
        expected: RelayResolveTimeCheckResult,
        passes: Boolean,
        resolver: RelayHostResolver,
    ) {
        assertEquals(expected, relayUrlResolveTimeCheckResult(url, resolver))
        assertEquals(passes, relayUrlPassesResolveTimeCheck(url, resolver))
    }

    private fun ipv4(
        a: Int,
        b: Int,
        c: Int,
        d: Int,
    ): InetAddress = InetAddress.getByAddress(byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte()))

    private fun classified(
        endpoint: String,
        policy: RelayEndpointPolicyFfi,
        normalizedEndpoint: String? = endpoint,
    ) = RelayEndpointClassificationFfi(endpoint, normalizedEndpoint, policy)

    private companion object {
        const val US_RELAY = "wss://relay.us.whitenoise.chat"
        const val EU_RELAY = "wss://relay.eu.whitenoise.chat"
        const val EXT = "wss://external.example"
        const val EXT_ONE = "wss://one.external.example"
        const val EXT_TWO = "wss://two.external.example"
        const val ONION_V3 = "duckduckgogg42xjoc72x3sjasowoarfbgcmvfimaftt6twagswzczad"
    }
}
