# PushWakeExhaustedCooldownCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/PushWakeExhaustedCooldownCoverageTest.kt)

## Invariant

A push wake, unlock or network return that arrives while a spent push-wake episode cools down is never lost: it records one owed reopen, durable work is queued for the end of the cooldown (or, behind a running final attempt, for the moment that attempt ends), and when the cooldown ends that work reopens one episode with a fresh four-attempt budget and runs a real catch-up. Several such edges in one cooldown share one queued successor. A failed run that spends the budget parks instead of retrying, and a queued request already at the worker's run cap (left by a system stop or an older install) never counts as the owner of a newer wake, so no wake joins a request that would end unread. The successor queued behind such a request carries no delay of its own, since WorkManager would count one from that request's exit: it starts when the request exits, and inside the cooldown it hands off to one due exactly when the cooldown ends. Spent work with no external edge during its cooldown stays parked: internal scheduling and stray worker runs neither reopen it nor run native work, so a failing device never re-arms itself. A successful final attempt serves a wake that landed during it at once, without waiting out the cooldown that attempt pre-set: a worker's successor starts when it ends, and a successor queued for a cooldown that no longer applies is pulled forward by the next wake. The store-level owed-reopen contract is also proved by [`PushTokenStoreTest`](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/PushTokenStoreTest.kt) and the early-run handoff by [`PushWakeRecoveryWorkerTest`](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/PushWakeRecoveryWorkerTest.kt).

## Owning primitive or boundary

`notifications/PushWakeEpisodeReopen.kt` with the admission paths in `PushTokenStore.kt`, `PushWakeRecoveryScheduler.kt`, `PushWakeRecoveryWorker.kt` and `PushWakeRecoveryCoordinator.kt`
