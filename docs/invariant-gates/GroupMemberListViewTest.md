# GroupMemberListViewTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/group/GroupMemberListViewTest.kt)

## Invariant

Members presents every linked-device activation value in one decided way: with its choices, as unavailable, or not at all. A final value, meaning the group already allows linked devices or can never have them, offers no device choice and is never shown as an unread or incomplete answer. A value added by a later MarmotKit fails the test until someone decides how to present it.

## Owning primitive or boundary

`GroupMemberDeviceStatus.of` in `ui/group/GroupMemberDeviceStatus.kt`
