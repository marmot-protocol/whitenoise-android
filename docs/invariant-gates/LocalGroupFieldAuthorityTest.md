# LocalGroupFieldAuthorityTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/LocalGroupFieldAuthorityTest.kt)

## Invariant

A locally committed name masks only names it superseded, never itself, so renaming back to an earlier name settles on agreement and a later remote rename still wins.

## Owning primitive or boundary

`state/LocalGroupFieldAuthority.kt`
