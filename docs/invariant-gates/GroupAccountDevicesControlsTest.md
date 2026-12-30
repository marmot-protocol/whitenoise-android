# GroupAccountDevicesControlsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/group/GroupAccountDevicesControlsTest.kt)

## Invariant

A linked-device warning outlives a refresh for the same account, group, runtime and role, including closing and reopening the screen while that refresh is held. Any other owner never sees it, and an answer that arrives late for an old owner is dropped. Only an answer for the group as it is now offers the action that turns linked devices on.

## Owning primitive or boundary

`ConversationAccountDevices` in `state/ConversationAccountDevices.kt`
