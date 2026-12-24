# RelayOperationStateTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/RelayOperationStateTest.kt)

## Invariant

Relay role changes wait their turn under the account's one operation gate, publish in tap order from the last confirmed lists and roll back alone on failure. None is accepted before the lists load. Each change reports to the page that queued it. Waiting changes outlast an account switch and end on sign-out or wipe of their account, or when the runtime is replaced.

## Owning primitive or boundary

`ui/settings/RelayListSession.kt` and `RelayOperationState` in `ui/settings/RelayListModel.kt`
