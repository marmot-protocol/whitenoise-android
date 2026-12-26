# GroupMemberChangeReplyTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/GroupMemberChangeReplyTest.kt)

## Invariant

Removing one person, making or removing an admin, stepping down and transferring admin rights are reported as done only when MDK answers that the change was published. A change that MDK took but no relay has confirmed is reported as still being sent, without a Retry, whatever the group on this device already shows. When the reply was lost, the group on this device decides. MDK takes people off it as soon as it accepts their removal, so such a removal is still being sent. It shows a new role only once a relay has the change, so that change is done, and a transfer of which only the grant shows says so. A transfer stops while its grant is still being sent. Everyone whose removal went out with another one learns that it is still being sent. Someone who left before that call was not part of it, so their removal is reported as not done because the group changed. The next change in the queue reads the group first, and a waiting invite keeps its turn.

## Owning primitive or boundary

`state/GroupChangeSettlement.kt` `groupChangeStillSending` and `groupChangeTaken`
