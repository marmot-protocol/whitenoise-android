# HiddenForwardFreshnessTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/HiddenForwardFreshnessTest.kt)

## Invariant

A photo that only MDK holds is rechecked every minute so Forward turns off when the file is removed. This applies to the photo in the chat, the open photo viewer, selected messages, and both the photo and the original message of a forward restored after a restart. The check runs only while its screen is at least started, and a hidden screen reads nothing. A check that comes due while hidden runs once on return.

## Owning primitive or boundary

`awaitNextForwardFreshnessCheck` in `state/ForwardLocalAttachmentAvailability.kt`
