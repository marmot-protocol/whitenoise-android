# AccountWipeMemberMuteRetentionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AccountWipeMemberMuteRetentionTest.kt)

## Invariant

Wipe selects only a remaining signed-in signing profile and preserves unrelated account data across refresh failures. A completed removal of an unlinked account retires that account's unlinked notice and no other notice, and a refused removal keeps it. An unlink notice still on its way when the account's copy is removed is not published afterwards, whether its handler was reading the accounts, had not started yet, or resumes after the account is listed again. A handler outdated that way begins no profile switch, so it cannot supersede one the user has pending.

## Owning primitive or boundary

`state/AppState.kt` wipe completion and `state/DeviceUnlinkedNotice.kt` `retireDeviceUnlinkedNotice`, with `state/AccountCopyLifetimes.kt`
