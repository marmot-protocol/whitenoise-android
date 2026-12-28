# GroupChangeAdmissionCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/GroupChangeAdmissionCoverageTest.kt)

## Invariant

Every Android call to an MDK group change that can be refused as catching up or undelivered goes through `runGroupChange` with the captured action and affected people, and no change takes the commit lock inside it. Acknowledgement, the quiet decline and the chat-list successor binding are exercised by `GroupChangeCommitLockTest`, `GroupDepartureQuestionTest` and `ChatListAdminHandoverQuestionTest`.

## Owning primitive or boundary

Group-change admission in `state/GroupChangeAdmission.kt` and its callers in `state/ChatsController.kt`, `state/ChatsControllerDeparture.kt`, `state/ConversationController.kt` and `state/AppState.kt`
