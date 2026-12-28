# PersonProfileScreenshotTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/profile/PersonProfileScreenshotTest.kt)

## Invariant

The shared profile action footer renders a borderless filled primary button in Light and Dark and a dark neutral borderless fill (`#262626`) with readable white text, icon, and busy progress indicator in AMOLED for both User profile (`Message`) and Groups in common (`Add to group` / `Add to another group`), and omits its footer divider at rest.

## Owning primitive or boundary

`PersonProfileBottomAction` in `ui/profile/PersonProfileContent.kt`
