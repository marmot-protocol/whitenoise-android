package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unique storable IDs, lossless codecs, `ss1:` keys built only by the key codec, and chat cleanup on deletion. */
class ScopedSettingsCoverageTest {
    /** IDs are unique, storable and clear of the reserved migration marker namespace. */
    @Test
    fun settingIdsAreUniqueAndStorable() {
        val ids = SCOPED_SETTING_KEYS.map { it.id }

        assertEquals(ids.distinct(), ids)
        ids.forEach { id ->
            assertNotNull(id, ScopedPreferenceKey.encode(SettingScope.Device, id))
            assertFalse(id, id.startsWith(MIGRATION_MARKER_PREFIX))
        }
        assertTrue(WideGroupMessagesPreferences.migration.markerId.startsWith(MIGRATION_MARKER_PREFIX))
    }

    /** Each key's factory default survives its codec, so a stored default reads back as itself. */
    @Test
    fun codecsRoundTripTheirDefaults() {
        SCOPED_SETTING_KEYS.forEach { key ->
            @Suppress("UNCHECKED_CAST")
            val typed = key as SettingKey<Any>
            val default = typed.default()
            assertEquals(key.id, default, typed.codec.decode(typed.codec.encode(default)))
        }
    }

    /** No main source spells an `ss1:` key or reuses the prefix except the store's constant and the key codec. */
    @Test
    fun onlyTheKeyCodecBuildsScopedKeys() {
        val literal = Regex(""""ss1:[^"]*"""")
        val offenders =
            appMainKotlinFiles().flatMap { file ->
                val code = file.readLines().filterNot(::isComment).joinToString("\n")
                val literals = literal.findAll(code).map { it.value }.filterNot { file.name to it in ALLOWED_LITERALS }
                val prefix = "SCOPED_SETTINGS_KEY_PREFIX".takeIf { it in code && file.name !in PREFIX_USERS }
                (literals + listOfNotNull(prefix)).map { "${file.name}: $it" }.toList()
            }

        assertEquals(emptyList<String>(), offenders)
    }

    /** Confirmed local deletion of a chat removes that account's chat-level settings with its other local data. */
    @Test
    fun confirmedLocalDeletionRemovesChatSettings() {
        val cleanup = mainSource("state/GroupLocalRemoval.kt").functionBody("finishLocalGroupDeleteCleanup")

        assertTrue("scopedSettings.removeChat(account, groupIdHex)" in cleanup)
    }

    private fun isComment(line: String): Boolean = line.trimStart().let { it.startsWith("*") || it.startsWith("//") }

    private companion object {
        const val MIGRATION_MARKER_PREFIX = "migration."
        val ALLOWED_LITERALS = setOf("ScopedSettingsStore.kt" to "\"ss1:\"")
        val PREFIX_USERS = setOf("ScopedPreferenceKey.kt", "ScopedSettingsStore.kt")
    }
}
