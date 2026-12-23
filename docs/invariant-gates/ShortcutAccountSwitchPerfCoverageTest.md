# ShortcutAccountSwitchPerfCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ShortcutAccountSwitchPerfCoverageTest.kt)

## Invariant

Ready signed-in shortcut-bar and profile-switcher account swaps skip redundant onboarding FFI and wipe-journal disk/mutex checks while failing closed on recorded entries or runtime replacement, hide previous Direct Share shortcuts asynchronously without stalling `publish()`, preserve clean unused isolated media decoder spares while retiring dirty workers off Main, seed the target account's own profile id before frame 1 while preserving `actionColors` and retained top-bar pixels across interactive switches, and serve instant bounded warm-cache hits that clear immediately on MDK/unread changes, App Lock, sign-out, wipe, or memory trim.

## Owning primitive or boundary

`ui/onboarding/setup/AccountSetupCoordinator.kt`, `state/AccountWipePrivateCleanup.kt`, `state/AccountWipeJournalIndex.kt`, `state/AppLauncherShortcuts.kt`, `media/sandbox/MediaWorkerPool.kt`, `media/sandbox/IsolatedMediaTransport.kt`, `state/AccountSwitcherPresentation.kt`, `ui/account/RetainedAccountAvatarPixels.kt`, `state/ShortcutAccountSwitchWarmCache.kt`
