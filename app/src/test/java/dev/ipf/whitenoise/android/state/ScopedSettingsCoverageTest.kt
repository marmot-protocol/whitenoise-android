package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSource
import dev.ipf.whitenoise.android.ui.RecentEmojiPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unique storable IDs, editable registry entries, lossless codecs, `ss1:` keys only from the key codec, cleanup. */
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
    }

    /** Every imported setting is registered, and each legacy family has its own marker in the reserved namespace. */
    @Test
    fun migrationsCoverRegisteredKeysWithDistinctMarkers() {
        val registered = SCOPED_SETTING_KEYS.map { it.id }.toSet()
        val migrations = SCOPED_SETTINGS_MIGRATIONS.values.distinct()
        val markers = migrations.map { it.markerId }

        assertTrue(SCOPED_SETTINGS_MIGRATIONS.keys.toString(), registered.containsAll(SCOPED_SETTINGS_MIGRATIONS.keys))
        assertEquals(markers.distinct(), markers)
        markers.forEach { assertTrue(it, it.startsWith(MIGRATION_MARKER_PREFIX)) }
    }

    /** Every registered setting is editable, and a setting without an editor names its factory default. */
    @Test
    fun registeredSettingsAreEditableAndMigrateOnce() {
        SCOPED_SETTINGS.forEach { spec ->
            @Suppress("UNCHECKED_CAST")
            val typed = spec as ScopedSettingSpec<Any>
            val id = spec.key.id
            assertTrue("$id has neither options nor an editor", spec.options.isNotEmpty() != (spec.editor != null))
            assertEquals(id, spec.options.map { it.value }.distinct(), spec.options.map { it.value })
            if (spec.editor == null) assertNotNull(id, typed.optionFor(typed.key.default()))
        }
    }

    /** Stored IDs are persisted, so each registered setting keeps the exact ID it shipped with. */
    @Test
    fun registeredSettingIdsAreStable() {
        assertEquals(
            listOf(
                "wide_group_messages",
                "collapse_long_messages",
                "header.shortcuts",
                "translation.enabled",
                "translation.target",
                "composer.toolbar",
                "reaction.shortcuts",
                "tts_auto_read",
                "bubble_colors",
            ),
            SCOPED_SETTING_KEYS.map { it.id },
        )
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

        assertTrue("removeChatSettings(account, groupIdHex)" in cleanup)
    }

    /**
     * Account cleanup never blocks a thread on the scoped settings commit lock. Retention runs inside the account-list
     * monitor, and another writer holds that lock while it waits for Main, which can be waiting on the monitor.
     */
    @Test
    fun accountCleanupNeverBlocksOnTheCommitLock() {
        val blocking =
            listOf("state/AccountResidueCleanup.kt", "state/AccountResidueStores.kt").filter {
                "runBlocking" in mainSource(it)
            }

        assertEquals(emptyList<String>(), blocking)
    }

    /** Each feature reads its value through the chat level where it applies, so account and chat choices reach it. */
    @Test
    fun featuresReadTheirChatValue() {
        FEATURE_READS.forEach { (file, read) -> assertTrue("$file: $read", read in mainSource(file)) }
    }

    /** Only the migration that imports a legacy key still names it, so no feature reads around its scoped value. */
    @Test
    fun legacyKeysStayInTheirMigration() {
        val offenders =
            appMainKotlinFiles().flatMap { file ->
                val code = file.readText()
                val named = LEGACY_KEYS.filter { (owner, key) -> file.name != owner && "\"$key\"" in code }
                named.values.map { "${file.name}: $it" }
            }

        assertEquals(emptyList<String>(), offenders)
    }

    private fun isComment(line: String): Boolean = line.trimStart().let { it.startsWith("*") || it.startsWith("//") }

    private companion object {
        const val MIGRATION_MARKER_PREFIX = "migration."
        val ALLOWED_LITERALS = setOf("ScopedSettingsStore.kt" to "\"ss1:\"")
        val PREFIX_USERS = setOf("ScopedPreferenceKey.kt", "ScopedSettingsStore.kt")
        val FEATURE_READS =
            mapOf(
                "ui/conversation/ConversationScreen.kt" to "appState.headerShortcutsForChat(",
                "state/HeaderShortcutPreferences.kt" to "settingForChat(HEADER_SHORTCUTS_SETTING, groupIdHex,",
                "ui/conversation/composer/ComposerBar.kt" to "appState.composerToolbarShown(",
                "state/ComposerToolbarPreference.kt" to "groupIdHex?.let { settingForChat(key, it, accountRef) }",
            )
        val LEGACY_KEYS =
            mapOf(
                "HeaderShortcutPreferences.kt" to HeaderShortcutPreferences.LEGACY_KEY,
                "ComposerToolbarPreference.kt" to ComposerToolbarPreferences.LEGACY_KEY,
                "RecentEmojiPreferences.kt" to RecentEmojiPreferences.QuickReactionEmojiKey,
            )
    }
}
