# ComposerWaitingTapCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/ComposerWaitingTapCoverageTest.kt)

## Invariant

A tap on an enabled Send is never lost while the recipients are being read. It goes out once when they are known, and ends without sending when the text, reply, edit state, chosen saved agent or files change. That holds for a Send that waits only for the model check's read, with no recipient preview, too. If the read does not finish, or if the saved agent becomes or stops being addressable during the wait, nothing is sent and an existing notice appears. The progress ring in Send's place covers only a Send that waits for the group's recipients and a send with files until it is accepted or refused.

## Owning primitive or boundary

`ComposerModelSendHolder.admitsTap`, `ComposerModelSendCheck.captureTap`, `SendWaitingTap` and `rememberSendWaiting`
