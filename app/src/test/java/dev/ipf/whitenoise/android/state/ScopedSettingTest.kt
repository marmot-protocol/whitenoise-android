package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Device, account and chat inheritance of the pure scoped setting resolver. */
class ScopedSettingTest {
    private val owner = SettingOwner("alice", "aa")
    private val account = SettingScope.Account(owner)
    private val chat = SettingScope.Chat(owner, "g1")

    /** Nothing stored anywhere resolves to the factory default. */
    @Test
    fun emptyScopesUseFactoryDefault() {
        val resolved = resolveSetting(WIDE_GROUP_MESSAGES_SETTING, chat) { null }

        assertEquals(ResolvedSetting(false, SettingSource.Factory, null), resolved)
    }

    /** Each absent level inherits the nearest stored ancestor. */
    @Test
    fun absentLevelsInheritNearestAncestor() {
        val device = mapOf<SettingScope, Boolean>(SettingScope.Device to true)
        val withAccount = device + (account to false)

        assertEquals(ResolvedSetting(true, SettingSource.Device, null), resolve(chat, device))
        assertEquals(ResolvedSetting(false, SettingSource.Account, null), resolve(chat, withAccount))
        assertEquals(ResolvedSetting(false, SettingSource.Account, false), resolve(account, withAccount))
        assertEquals(ResolvedSetting(true, SettingSource.Device, true), resolve(SettingScope.Device, withAccount))
    }

    /** An explicit chat value wins even when it equals the inherited value. */
    @Test
    fun explicitValueEqualToParentStillWins() {
        val stored = mapOf(SettingScope.Device to true, account to true, chat to true)

        assertEquals(ResolvedSetting(true, SettingSource.Chat, true), resolve(chat, stored))
    }

    /** A level the key does not allow is never read, even when a value is stored there. */
    @Test
    fun disallowedLevelsAreSkipped() {
        val key = WIDE_GROUP_MESSAGES_SETTING.copy(allowedScopes = setOf(SettingLevel.Device, SettingLevel.Chat))
        val stored = mapOf(SettingScope.Device to false, account to true)

        val atChat = resolveSetting(key, chat) { stored[it] }
        val atAccount = resolveSetting(key, account) { stored[it] }

        assertEquals(ResolvedSetting(false, SettingSource.Device, null), atChat)
        assertNull(atAccount.explicitValue)
        assertEquals(SettingSource.Device, atAccount.source)
    }

    /** The boolean codec accepts only its own spellings. */
    @Test
    fun booleanCodecRejectsMalformedValues() {
        assertEquals(true, BooleanSettingCodec.decode("true"))
        assertEquals(false, BooleanSettingCodec.decode("false"))
        listOf("TRUE", "1", "", "yes").forEach { assertNull(BooleanSettingCodec.decode(it)) }
    }

    /** Resolves at [at] with [stored] as the only explicit values. */
    private fun resolve(
        at: SettingScope,
        stored: Map<SettingScope, Boolean>,
    ) = resolveSetting(WIDE_GROUP_MESSAGES_SETTING, at) { stored[it] }
}
