# GroupDetailsFirstFrameTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/group/GroupDetailsFirstFrameTest.kt)

## Invariant

Once a group chat is on screen and its member list is verified, the app reads the linked-devices answer once from device storage so the first frame of Chat info may show the linked-devices line. That read happens once per opened chat, and new messages do not cause another. The encryption line ("Quantum-safe" footer) is never shown from memory and waits for a fresh read, and the linked-devices switch in Manage group waits for a fresh answer about the group as it is now. Chat info reserves empty space for the encryption line from the first frame until the fresh read answers so nothing moves, and reserves no space for a chat the user has left.

## Owning primitive or boundary

`ConversationAccountDevices.readAhead` in `state/ConversationAccountDevices.kt` and `ChatEncryptionFooterSlot` in `ui/group/ChatEncryptionStatus.kt`
