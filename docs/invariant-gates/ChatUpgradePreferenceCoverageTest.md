# ChatUpgradePreferenceCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ChatUpgradePreferenceCoverageTest.kt)

## Invariant

Every account-scoped preference file in `AccountResidueCoverageTest` and every key prefix in `MAIN_PREFERENCE_ACCOUNT_KEY_PREFIXES` has a recorded MLS chat-upgrade decision: either migrated in `ChatUpgrade` with candidate discovery or explicitly classified as not per-chat. Canonical `ss1:` chat settings move with the chat's pending legacy keys under the save order, and cold-start discovery includes chats with only canonical values.

## Owning primitive or boundary

`state/ChatUpgrade.kt`, `state/ChatUpgradeLocalPreferences.kt`, `state/AccountResidueStores.kt`, `state/ScopedSettingsStoreQueries.kt`
