# ComposerWaitingTapCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/ComposerWaitingTapCoverageTest.kt)

## Invariant

A tap on an enabled Send is never lost while the recipients are being read. It goes out once when they are known, and ends without sending when the text, reply, edit state, chosen saved agent or files change. If the read does not finish, or if the saved agent is missing from the verified member list or can no longer be addressed, nothing is sent and a notice appears. The progress ring in Send's place covers only a Send that waits for the group's recipients and a send with files until it is accepted or refused.

## Owning primitive or boundary

`ComposerModelSendHolder.admitsTap`, `SendWaitingTap` and `rememberSendWaiting`
