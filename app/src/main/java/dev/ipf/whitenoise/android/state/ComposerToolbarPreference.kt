package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.settings.ComposerToolbarLevelEditor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Stores a whole toolbar configuration as the versioned record; a malformed record reads as the default toolbar. */
internal object ComposerToolbarCodec : SettingCodec<ComposerToolbarSettings> {
    /** Stores the normalized toolbar in its existing versioned format. */
    override fun encode(value: ComposerToolbarSettings): String = value.encode()

    /** Applies the toolbar's version-specific defaults when reading a saved record. */
    override fun decode(stored: String): ComposerToolbarSettings = ComposerToolbarSettings.decode(stored)
}

/**
 * The composer toolbar: shortcuts, their order and physical sides, layout and voice placement. Each level stores the
 * whole configuration, so a level never mixes its own choices with a parent's.
 */
internal val COMPOSER_TOOLBAR_SETTING =
    SettingKey(
        id = "composer.toolbar",
        codec = ComposerToolbarCodec,
        default = { ComposerToolbarSettings() },
        allowedScopes = setOf(SettingLevel.Device, SettingLevel.Account, SettingLevel.Chat),
    )

/**
 * The legacy device-wide `composer_toolbar_v1` record, read only to import it into [COMPOSER_TOOLBAR_SETTING]. There
 * were never account or chat toolbars to import.
 */
internal object ComposerToolbarPreferences {
    internal const val LEGACY_KEY = "composer_toolbar_v1"

    /** Imports the device record through the versioned decoder, so older records gain the same upgrades as before. */
    val migration =
        ScopedSettingsMigration(
            markerId = "migration.composer_toolbar",
            device = { raw -> importDevice(raw) },
            owner = { _, _, _ -> LegacyImport() },
        )

    /** A non-string legacy value read as the default toolbar before; it stays for recovery rather than a guess. */
    private fun importDevice(raw: Map<String, *>): LegacyImport {
        val stored = raw[LEGACY_KEY] as? String ?: return LegacyImport()
        val key = ScopedPreferenceKey.encode(SettingScope.Device, COMPOSER_TOOLBAR_SETTING.id)
        val value = ComposerToolbarSettings.decode(stored).encode()
        return LegacyImport(
            values = key?.let { mapOf(it to value) }.orEmpty(),
            retire = setOf(LEGACY_KEY),
        )
    }
}

/**
 * The composer toolbar in the shared scoped-settings UI: one toolbar per device, account or chat. After each save,
 * saved Agent targets of chats whose toolbar no longer shows Agent are dropped.
 */
internal val COMPOSER_TOOLBAR =
    ScopedSettingSpec(
        key = COMPOSER_TOOLBAR_SETTING,
        title = R.string.composer_settings,
        icon = R.drawable.ic_edit_note,
        editor = ComposerToolbarLevelEditor,
        description = R.string.composer_settings_detail,
        migration = ComposerToolbarPreferences.migration,
        afterSave = { dropHiddenAgentTargets() },
    )

/** The device toolbar, which accounts and chats without their own toolbar follow. */
internal fun WhiteNoiseAppState.composerToolbarForDevice() = settingForDevice(COMPOSER_TOOLBAR_SETTING)

/**
 * The toolbar of chat [groupIdHex] of [accountRef]; without a chat, or before that account loads, the device toolbar
 * applies.
 */
internal fun WhiteNoiseAppState.composerToolbarForChat(
    groupIdHex: String?,
    accountRef: String?,
): ResolvedSetting<ComposerToolbarSettings> {
    val key = COMPOSER_TOOLBAR_SETTING
    return groupIdHex?.let { settingForChat(key, it, accountRef) } ?: settingForDevice(key)
}

/** The toolbar the composer of chat [groupIdHex] shows; without app state, as in previews, the default toolbar. */
internal fun WhiteNoiseAppState?.composerToolbarShown(
    groupIdHex: String?,
    accountRef: String?,
): ComposerToolbarSettings = this?.composerToolbarForChat(groupIdHex, accountRef)?.value ?: ComposerToolbarSettings()

/** Whether chat [groupIdHex] of [accountRef] shows the Agent shortcut, which gates its saved Agent target. */
internal fun WhiteNoiseAppState.agentShortcutPinned(
    accountRef: String?,
    groupIdHex: String,
): Boolean {
    val toolbar = composerToolbarForChat(groupIdHex, accountRef).value
    return ComposerShortcut.Agent in toolbar.displayedShortcuts
}

/** The device toolbar saver of the Settings editor, saving in request order with the other scoped settings. */
internal fun WhiteNoiseAppState.newComposerToolbarPreference(): ComposerToolbarPreference =
    ComposerToolbarPreference(
        scope = mutationsScope,
        read = { composerToolbarForDevice().value },
        commit = { next ->
            scopedSettings.saveOrder.withLock { saveSetting(COMPOSER_TOOLBAR_SETTING, SettingScope.Device, next) }
        },
    )

/**
 * Saves the device toolbar for the Settings editor, which saves each completed change and offers a retry when one
 * fails. [value] is the committed device toolbar; [requestedValue] keeps the latest choice, including a failed one.
 */
internal class ComposerToolbarPreference(
    private val scope: CoroutineScope,
    private val read: () -> ComposerToolbarSettings,
    private val commit: suspend (ComposerToolbarSettings) -> Result<Unit>,
) {
    val value: ComposerToolbarSettings get() = read()
    var saving by mutableStateOf(false)
        private set
    private var requested by mutableStateOf<ComposerToolbarSettings?>(null)

    /** The latest choice while it saves or after it failed, else the committed toolbar. */
    val requestedValue: ComposerToolbarSettings get() = requested ?: value
    var failed by mutableStateOf(false)
        private set
    private var latestRequest = 0
    private var pendingSaves = 0

    /** Saves every completed edit in order; [onComplete] reports whether this edit committed. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun save(
        settings: ComposerToolbarSettings,
        onComplete: (Boolean) -> Unit,
    ) {
        val next = settings.normalized()
        val request = ++latestRequest
        failed = false
        if (!saving && next == value) {
            requested = null
            onComplete(true)
            return
        }
        requested = next
        pendingSaves++
        saving = true
        scope.launch(start = CoroutineStart.ATOMIC) {
            var committed = false
            try {
                committed = commit(next).isSuccess
            } finally {
                withContext(NonCancellable) { finish(request, committed, onComplete) }
            }
        }
    }

    /** Completes one request and updates retry state only for the latest edit. */
    private fun finish(
        request: Int,
        committed: Boolean,
        onComplete: (Boolean) -> Unit,
    ) {
        if (request == latestRequest) {
            failed = !committed
            if (committed) requested = null
        }
        pendingSaves--
        saving = pendingSaves > 0
        onComplete(committed)
    }
}
