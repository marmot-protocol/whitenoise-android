# ChatListProfileRefreshScopeCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ChatListProfileRefreshScopeCoverageTest.kt)

## Invariant

Chat-list profile refreshes stay bounded to rendered identities (last-message sender, pending-invite welcomer/peer, and unnamed 2-person DM peer) rather than fanning out across full group rosters or admins, and every `ChatsController` refresh entry point defers relay refreshes via `pendingStoppedProfileRefresh` while no shell Activity is started.

## Owning primitive or boundary

`state/ChatsControllerGroupProfileRequests.kt`, `state/ChatsController.kt`, `state/ChatsControllerRows.kt`, `state/ChatsControllerInitialMembers.kt`, `state/ChatsControllerMemberSnapshots.kt` and `state/ChatsControllerProjection.kt`
