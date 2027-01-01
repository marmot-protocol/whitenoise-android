# ShellRestoreContractTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/ShellRestoreContractTest.kt)

## Invariant

A restored conversation outside the loaded chat window opens only for its saved account. A delayed lookup must respect subsequent navigation and leave the route recoverable when the lookup fails temporarily.

## Owning primitive or boundary

`ui/navigation/MainShellStateHolder.kt` and `ui/navigation/ChatUpgradeRoute.kt`
