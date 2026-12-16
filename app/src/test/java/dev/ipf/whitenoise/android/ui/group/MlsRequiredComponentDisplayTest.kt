package dev.ipf.whitenoise.android.ui.group

import org.junit.Assert.assertEquals
import org.junit.Test

class MlsRequiredComponentDisplayTest {
    @Test fun mapsAllKnownMlsRequiredComponentsAndFormatsHexIds() {
        val expected =
            mapOf(
                0x0001u.toUShort() to ("App Components" to "0x0001"),
                0x0002u.toUShort() to ("Safe AAD" to "0x0002"),
                0x8001u.toUShort() to ("Group Profile" to "0x8001"),
                0x8002u.toUShort() to ("Blossom Image" to "0x8002"),
                0x8003u.toUShort() to ("Admin Policy" to "0x8003"),
                0x8004u.toUShort() to ("Nostr Routing" to "0x8004"),
                0x8005u.toUShort() to ("Message Retention" to "0x8005"),
                0x8006u.toUShort() to ("Agent Text Stream (QUIC)" to "0x8006"),
                0x8007u.toUShort() to ("Group Avatar URL" to "0x8007"),
                0x8008u.toUShort() to ("Encrypted Media v1" to "0x8008"),
                0x8009u.toUShort() to ("Identity Proof v2" to "0x8009"),
                0x800bu.toUShort() to ("Encrypted Media v2" to "0x800b"),
                0x800cu.toUShort() to ("Group Lifecycle" to "0x800c"),
                0x800du.toUShort() to ("Account Devices" to "0x800d"),
                0x800eu.toUShort() to ("Device Roster" to "0x800e"),
                0x800fu.toUShort() to ("Device Tag" to "0x800f"),
                0x8010u.toUShort() to ("Group ReInit" to "0x8010"),
                0x8011u.toUShort() to ("Identity Proof v3 (PQ)" to "0x8011"),
                0x8013u.toUShort() to ("Leaf Instance" to "0x8013"),
                0x8014u.toUShort() to ("Welcome Wrap Key (PQ)" to "0x8014"),
                0xf2e1u.toUShort() to ("Ratchet Tree Reference" to "0xf2e1"),
                0xf2e3u.toUShort() to ("Push Notifications v2" to "0xf2e3"),
                0xf2f1u.toUShort() to ("Legacy Identity Proof" to "0xf2f1"),
            )
        expected.forEach { (id, pair) ->
            val display = formatMlsRequiredComponent(id, unknownLabel = "Unknown")
            assertEquals(pair.first, display.name)
            assertEquals(pair.second, display.hexId)
        }
    }

    @Test fun unknownComponentUsesLocalizedUnknownLabelWithLowercaseHexId() {
        val display = formatMlsRequiredComponent(0x9a1bu, unknownLabel = "Unknown")
        assertEquals("Unknown", display.name)
        assertEquals("0x9a1b", display.hexId)
    }
}
