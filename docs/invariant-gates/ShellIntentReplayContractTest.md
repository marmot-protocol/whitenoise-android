# ShellIntentReplayContractTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/ShellIntentReplayContractTest.kt)

## Invariant

A recreated shell routes each inbound intent at most once: a handled or superseded launch intent is not routed again after recreation or process death, a launch route still pending at process death is restored once, a restored account chooser stays open, and a pin tap held for the App Lock decision outranks an older pending link.

## Owning primitive or boundary

`MainActivity` intent intake and `LaunchIntentReplay`
