# GroupSyncStatusTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/GroupSyncStatusTest.kt)

## Invariant

Native stall escalations apply only to the affected account and chat. Delivery refusals never start or extend a warning. Same-chat progress beyond the stalled epoch or expiry clears the stall. A rejoin or rollback retires the epoch confirmed before it, so a stall at the restored epoch still warns. A rejoin also clears the previous local copy's stall. Routine catch-up refreshes history evidence without creating a chat warning.

## Owning primitive or boundary

`state/GroupSyncStatus.kt`
