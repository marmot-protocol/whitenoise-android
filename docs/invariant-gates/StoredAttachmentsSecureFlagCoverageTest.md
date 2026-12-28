# StoredAttachmentsSecureFlagCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/StoredAttachmentsSecureFlagCoverageTest.kt)

## Invariant

The Manage storage attachment list holds `FLAG_SECURE` on its window unless the user allows chat screenshots, and follows that setting live. The full-screen viewer it opens inherits the flag through its dialog's default secure policy; this gate does not check the dialog window.

## Owning primitive or boundary

`StoredAttachmentsContent` in `ui/settings/StoredAttachmentsScreen.kt`
