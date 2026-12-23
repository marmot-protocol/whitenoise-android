# ShortcutAccountSwitchWarmupCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ShortcutAccountSwitchWarmupCoverageTest.kt)

## Invariant

Inactive shortcut refills share the first idle deadline, preserve a follow-up when requests arrive during a read, cancel on cache clear, and let deferred foreground catch-up and notification opens go first.

## Owning primitive or boundary

`state/ShortcutAccountSwitchWarmCache.kt`, `state/NotificationOpenPriorityCoordinator.kt`
