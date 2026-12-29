package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The `ss1:` key codec: exact labels, normalized IDs and canonical-only parsing. */
class ScopedPreferenceKeyTest {
    /** Each level has its documented shape. */
    @Test
    fun encodesEachLevel() {
        val owner = SettingOwner("alice", " ABcd ")

        assertEquals("ss1:d:wide_group_messages", encode(SettingScope.Device))
        assertEquals("ss1:a:5:alice:abcd:wide_group_messages", encode(SettingScope.Account(owner)))
        assertEquals("ss1:c:5:alice:abcd:ff00:wide_group_messages", encode(SettingScope.Chat(owner, "FF00")))
    }

    /** A label that prefixes another label, or holds delimiters, stays its own owner after a round trip. */
    @Test
    fun prefixCollidingAndDelimitedLabelsRoundTrip() {
        val labels = listOf("al", "alice", "al:ice", "a:b c ", " alice", "5:alice", "ünï")
        val keys = labels.map { requireNotNull(encode(SettingScope.Chat(SettingOwner(it, "aa"), "g"))) }

        assertEquals(labels.size, keys.toSet().size)
        labels.zip(keys).forEach { (label, key) ->
            val parsed = requireNotNull(ScopedPreferenceKey.parse(key)) { key }
            assertEquals(SettingScope.Chat(SettingOwner(label, "aa"), "g"), parsed.scope)
            assertEquals(key, parsed.encode())
        }
    }

    /** Mixed-case group and account IDs share one key, and only the lowercase spelling parses. */
    @Test
    fun mixedCaseIdentifiersNormalize() {
        val upper = encode(SettingScope.Chat(SettingOwner("Alice", "AA"), "ABCDEF"))
        val lower = encode(SettingScope.Chat(SettingOwner("Alice", "aa"), "abcdef"))

        assertEquals(lower, upper)
        assertNull(ScopedPreferenceKey.parse("ss1:c:5:Alice:AA:abcdef:wide_group_messages"))
        assertNull(ScopedPreferenceKey.parse("ss1:c:5:Alice:aa:ABCDEF:wide_group_messages"))
        assertNotEquals(lower, encode(SettingScope.Chat(SettingOwner("alice", "aa"), "abcdef")))
    }

    /** Identifiers that cannot be stored unambiguously produce no key. */
    @Test
    fun rejectsUnstorableIdentifiers() {
        assertNull(encode(SettingScope.Account(SettingOwner(" ", "aa"))))
        assertNull(encode(SettingScope.Account(SettingOwner("a", ""))))
        assertNull(encode(SettingScope.Account(SettingOwner("a", "a:b"))))
        assertNull(encode(SettingScope.Chat(SettingOwner("a", "aa"), "g h")))
        assertNull(encode(SettingScope.Chat(SettingOwner("a", "aa"), "g:h")))
        assertNull(ScopedPreferenceKey.encode(SettingScope.Device, "Wide"))
        assertNull(ScopedPreferenceKey.encode(SettingScope.Device, "a:b"))
    }

    /** Keys this encoder would not write never parse. */
    @Test
    fun parsesOnlyCanonicalKeys() {
        listOf(
            "ss1:",
            "ss1:d:",
            "ss1:x:wide",
            "ss1:a:05:alice:aa:wide",
            "ss1:a:9:alice:aa:wide",
            "ss1:a:5:alice:aa",
            "ss1:a:5:alice:aa:g:wide",
            "ss1:c:5:alice:aa:wide",
            "ss1:c:-1:alice:aa:g:wide",
            "ss1:a::alice:aa:wide",
            "ss1:a:2147483647:x",
            "ss1:c:2147483647:alice:aa:g:wide",
            "wide_group_messages_global",
        ).forEach { assertNull(it, ScopedPreferenceKey.parse(it)) }
    }

    private fun encode(scope: SettingScope) = ScopedPreferenceKey.encode(scope, WIDE_GROUP_MESSAGES_SETTING.id)

    /** Setting IDs hold only `a-z`, `0-9`, `_` and `.`, and IDs that need trimming or lowercasing still normalize. */
    @Test
    fun settingIdsAndIdentifiersAreCheckedCharacterByCharacter() {
        val accepted = listOf("a", "z9", "wide_group_messages", "a.b_c.0")
        val rejected = listOf("", " ", "A", "a b", "a-b", "a:b", "é", "a\n", "`", "{", "/")
        accepted.forEach { assertEquals("ss1:d:$it", ScopedPreferenceKey.encode(SettingScope.Device, it)) }
        rejected.forEach { assertNull(it, ScopedPreferenceKey.encode(SettingScope.Device, it)) }

        assertEquals("ab09", ScopedPreferenceKey.normalizedId("ab09"))
        assertEquals("ab09", ScopedPreferenceKey.normalizedId(" AB09\n"))
        assertEquals("ab-é", ScopedPreferenceKey.normalizedId("AB-É"))
        listOf("", " ", "a b", "a:b").forEach { assertNull(it, ScopedPreferenceKey.normalizedId(it)) }
    }
}
