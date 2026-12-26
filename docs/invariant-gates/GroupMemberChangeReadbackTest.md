# GroupMemberChangeReadbackTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/GroupMemberChangeReadbackTest.kt)

## Invariant

A change of members or roles that MDK refused is never reported as taken by MDK, even when the group read again shows the same change from someone else. A role that the group no longer lists because the person left is not a completed change either. Nothing is reported once the account was switched, signed out or wiped, before the reply or while the group is being read again, also when the same account is back by then. The chat and the chat list show the roles that were read. The chat list keeps what it learned while that read was on its way, from an update, a reconnect or a new binding, and never shows an answer that belongs to an earlier visit. A profile reads a group whose answer was overtaken as often as an open chat does.

## Owning primitive or boundary

`state/GroupChangeRefusal.kt` `groupChangeRefusal`, `state/ConversationControllerRoster.kt` `ownsRosterChange`, `state/ManagementSnapshotRead.kt` `refreshRosterAuthority`, `state/ChatsControllerGroupReadback.kt` `ListedGroupRead`
