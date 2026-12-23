# AppReviewDemoTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AppReviewDemoTest.kt)

## Invariant

Demo setup writes profiles, chats and messages only for an account it created in this run; an account that was already present, including a resumed unfinished sign-up, is refused before any demo side effect.

## Owning primitive or boundary

`AppReviewDemo.ensureDemoAccount`
