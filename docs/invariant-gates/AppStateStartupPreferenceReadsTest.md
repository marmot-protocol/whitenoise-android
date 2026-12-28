# AppStateStartupPreferenceReadsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AppStateStartupPreferenceReadsTest.kt)

## Invariant

Building the app state on the main thread reads only the preference files the first screen draws, opens only those plus two named files that it opens without reading, leaves lazy preference/cleanup holders uninitialized until first use, and startup diagnostics `attach`/`bind` defer `filesDir`/`noBackupFilesDir` resolution off the main thread until first write or export.

## Owning primitive or boundary

`WhiteNoiseAppState` construction, `DictationDiagnostics.attach`, `DmCreationDiagnostics.attach`, `PerformanceDiagnostics.bind`, and the Read Aloud, dictation, vibration and public preview preference holders
