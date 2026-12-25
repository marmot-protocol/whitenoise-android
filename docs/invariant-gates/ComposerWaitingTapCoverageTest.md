# ComposerWaitingTapCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/ComposerWaitingTapCoverageTest.kt)

## Invariant

A tap on an enabled Send is never lost while the recipients are being read. It goes out once when they are known, ends when the text, reply or files change, and is reported when the read does not finish. While a tapped Send is still working, its place shows progress.

## Owning primitive or boundary

`ComposerModelSendHolder.admitsTap`, `SendWaitingTap` and `rememberSendWaiting`
