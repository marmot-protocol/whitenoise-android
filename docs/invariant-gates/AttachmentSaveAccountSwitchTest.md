# AttachmentSaveAccountSwitchTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/AttachmentSaveAccountSwitchTest.kt)

## Invariant

A save started from a chat message reports its result as an app-wide notice over its open chat, after the chat closes, or in another chat opened later, and a cancelled save reports in a chat opened later or after an account switch. Closing a chat leaves a message save running, and an account switch lets a message save, a viewer save, or a save that joined a download finish. An account switch stops other downloads; after a switch, cancelling a save's download fails the save, and wiping the save's account stops both the save and its download. A save from the encrypted cache leaves nothing in memory.

## Owning primitive or boundary

`ui/conversation/media/MediaSavePresentation.kt` `presentAttachmentSaveOutcome` and `ui/conversation/media/MessageAttachmentSave.kt`
