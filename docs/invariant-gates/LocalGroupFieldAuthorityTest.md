# LocalGroupFieldAuthorityTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/LocalGroupFieldAuthorityTest.kt)

## Invariant

A locally committed name masks only names it superseded, never itself, so renaming back to an earlier name settles on agreement and a later remote rename still wins.

Once the group's live updates have delivered the saved value, even before the save returns, the next live update is shown. A one-time read from before the save still cannot restore the replaced value.

## Owning primitive or boundary

`state/LocalGroupFieldAuthority.kt`
