# RelayRepairTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/RelayRepairTest.kt)

## Invariant

Fix setup publishes only the relay repair MDK proposed and the person confirmed on screen. A changed proposal needs a new confirmation, and a repair counts as finished only when the lists read back as previewed.

## Owning primitive or boundary

`RelayRepairState` in `ui/settings/RelayRepair.kt`, bound to one account by `rememberRelayRepair`
