# RelayOperationStateTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/RelayOperationStateTest.kt)

## Invariant

Relay role changes wait their turn under the account's one operation gate, publish in tap order from the last confirmed lists and roll back alone on failure. None is accepted before the lists load, and waiting changes end with the account session.

## Owning primitive or boundary

`ui/settings/RelayListSession.kt` and `RelayOperationState` in `ui/settings/RelayListModel.kt`
