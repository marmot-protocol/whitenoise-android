# ChatEncryptionStatusTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/group/ChatEncryptionStatusTest.kt)

## Invariant

Chat and Group Info show the quantum-safe footer only when MDK's `encryptionStatus` is post-quantum for the active chat on screen, whether it was created that way or upgraded. Classical and unavailable chats, required components such as Identity Proof v3 or Group ReInit, a read answered for another group, and non-member, pending, leaving, disbanding, disbanded or unrecoverable chats never show it. Developer tools reads the same status, so its quantum-safe answer always matches the footer, and upgrade notices never read as a confirmed encryption.

## Owning primitive or boundary

`ui/group/ChatEncryptionStatus.kt` (`isEligibleForActiveEncryptionStatus`, `activeChatEncryption`, `resolveChatEncryptionStatus`, `chatEncryptionLabel`)
