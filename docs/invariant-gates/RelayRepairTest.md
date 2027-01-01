# RelayRepairTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/RelayRepairTest.kt)

## Invariant

Fix setup publishes only the relay repair MDK proposed and the person confirmed on screen. It never offers a repair that takes a relay out of profile relays only for its size limit; a repair for the inbox alone is offered instead when there is one. A changed proposal needs a new confirmation, and a repair counts as finished only when the lists read back as previewed. When only one list is published, it is called updated only if it reads back as previewed.

## Owning primitive or boundary

`RelayRepairState` in `ui/settings/RelayRepair.kt`, bound to one account by `rememberRelayRepair`
