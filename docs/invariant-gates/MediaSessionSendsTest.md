# MediaSessionSendsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/MediaSessionSendsTest.kt)

## Invariant

A media session reset ends only the media sends it must not carry. An account switch cancels no send and keeps each conversation with a retained or running media send, so it finishes for the account that started it; only idle conversations end. Sign-out and wipe end every send of the departing account and keep other accounts' sends.

## Owning primitive or boundary

`state/MediaSessionSends.kt` `endMediaSessionSends` and `endAccountMediaSends`
