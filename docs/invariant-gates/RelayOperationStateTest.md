# RelayOperationStateTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/RelayOperationStateTest.kt)

## Invariant

Relay role changes wait their turn under the account's one operation gate, publish in tap order from the last confirmed lists and roll back alone on failure. None is accepted before the lists load. Each change reports to the page that queued it. Waiting changes outlast an account switch. They end when their account is wiped or removed, also when it is signed in again before they publish, and when the runtime is replaced. Signing out and in again before their turn keeps them; a turn that comes while the account is signed out ends them. The sign-out, wipe and runtime rules are tested by [RelaysScreenAccountSwitchTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/RelaysScreenAccountSwitchTest.kt).

## Owning primitive or boundary

`ui/settings/RelayListSession.kt` and `RelayOperationState` in `ui/settings/RelayListModel.kt`
