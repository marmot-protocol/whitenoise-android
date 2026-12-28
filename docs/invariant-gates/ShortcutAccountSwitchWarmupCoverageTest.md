# ShortcutAccountSwitchWarmupCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ShortcutAccountSwitchWarmupCoverageTest.kt)

## Invariant

Inactive shortcut refills share the earliest deadline, read each changed account at most once per gap while always reading its last change, preserve a follow-up when requests arrive during a read, drop waiting refills and gaps on cache clear or account removal, and let deferred foreground catch-up and notification opens go first.

## Owning primitive or boundary

`state/ShortcutAccountSwitchWarmCache.kt`, `state/ShortcutRefillQueue.kt`, `state/NotificationOpenPriorityCoordinator.kt`
