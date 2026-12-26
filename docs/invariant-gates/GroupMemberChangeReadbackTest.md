# GroupMemberChangeReadbackTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/GroupMemberChangeReadbackTest.kt)

## Invariant

A change of members or roles that MDK refused is never reported as still being sent, even when the group read again shows the same change from someone else. A role that the group no longer lists because the person left is not a completed change either. Nothing is reported once the account was switched, signed out or wiped, before the reply or while the group is being read again. The chat and the chat list show the roles that were read.

## Owning primitive or boundary

`state/GroupChangeRefusal.kt` `groupChangeRefusal`, `state/ConversationControllerRoster.kt` `ownsRosterChange`
