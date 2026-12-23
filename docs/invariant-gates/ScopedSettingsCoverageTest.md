# ScopedSettingsCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ScopedSettingsCoverageTest.kt)

## Invariant

Every registered scoped setting has a unique ID the key codec can store, outside the reserved `migration.` marker namespace, and its codec reads its own default back. Each entry offers either options naming its default or its own editor, and owns a distinct `migration.` marker. No main source spells an `ss1:` key: only the key codec builds them from the store's prefix constant, so every value stays parseable for inheritance, owner cleanup and chat deletion. Confirmed local deletion of a chat removes its chat-level values for that account, importing pending legacy choices first so none can restore them.

## Owning primitive or boundary

`state/ScopedSettingsRegistry.kt` `SCOPED_SETTINGS`, `state/ScopedPreferenceKey.kt`, `state/ScopedSettingsStore.kt`, `finishLocalGroupDeleteCleanup` in `state/GroupLocalRemoval.kt`
