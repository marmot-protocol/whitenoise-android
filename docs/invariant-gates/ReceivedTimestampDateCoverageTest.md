# ReceivedTimestampDateCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/core/ReceivedTimestampDateCoverageTest.kt)

## Invariant

Raw received epoch-second conversion belongs to IdentityFormatter, which bounds it by the 9999-12-31 displayable window; explicit device-clock and signed-timestamp input sites are classified separately. Conversation day separators, media month grouping and attachment-library days use the bounded date helpers, so an accepted message with an out-of-range timestamp renders an unknown or clamped date safely during composition.

## Owning primitive or boundary

`core/IdentityFormatter.kt` `instant`, `epochMillis`, `localDate`, `clampedLocalDate` and `MAX_DISPLAYABLE_EPOCH_SECONDS`
