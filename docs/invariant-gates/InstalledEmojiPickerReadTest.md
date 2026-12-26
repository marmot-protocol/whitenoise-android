# InstalledEmojiPickerReadTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/InstalledEmojiPickerReadTest.kt)

## Invariant

A failed read of the account's installed emoji sets is retried once, so the sets appear without reopening the chat or picker. A second failure stops the reads.

## Owning primitive or boundary

`ui/InstalledEmojiPicker.kt` (`rememberInstalledEmojiPicker`)
