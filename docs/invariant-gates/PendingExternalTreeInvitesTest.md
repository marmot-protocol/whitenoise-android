# PendingExternalTreeInvitesTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/PendingExternalTreeInvitesTest.kt)

## Invariant

Consent-pending invites mirror MDK for one account: only matching events refresh the list, only a shown delivery can be answered, answers are single-flight, failures retain retryable invites, and cancelled or retired owners never publish late results or start new actions.

## Owning primitive or boundary

`state/PendingExternalTreeInvites.kt`
