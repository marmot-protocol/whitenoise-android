package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.runBlocking
import org.robolectric.shadows.ShadowLooper

/** Saves the device auto-read default as Text to speech settings does, then lets the change watcher run. */
internal fun WhiteNoiseAppState.saveTtsAutoReadDeviceDefault(on: Boolean) = saveTtsAutoRead(SettingScope.Device, on)

/** Saves the active account's auto-read choice for chat [groupIdHex], or clears it when null, then lets it apply. */
internal fun WhiteNoiseAppState.saveTtsAutoReadInChat(
    groupIdHex: String,
    on: Boolean?,
) = saveTtsAutoRead(SettingScope.Chat(requireNotNull(settingOwner()), groupIdHex), on)

/** Saves [on] at [scope], or clears it when null, then runs the main looper so the watcher applies it. */
private fun WhiteNoiseAppState.saveTtsAutoRead(
    scope: SettingScope,
    on: Boolean?,
) {
    runBlocking { saveSetting(TTS_AUTO_READ_SETTING, scope, on).getOrThrow() }
    ShadowLooper.idleMainLooper()
}
