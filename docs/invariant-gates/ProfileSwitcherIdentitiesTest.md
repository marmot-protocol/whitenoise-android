# ProfileSwitcherIdentitiesTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/account/ProfileSwitcherIdentitiesTest.kt)

## Invariant

While the Switch profile sheet is on screen, a row that has shown a name, key and picture keeps them when an account switch clears the profile caches. A profile that has loaded again shows its current name and picture, including a removed one. Nothing remembered outlives the sheet.

## Owning primitive or boundary

`ProfileSwitcherIdentities` in `ui/account/ProfileSwitcherIdentities.kt`, owned by `AccountSelectorSheet`
