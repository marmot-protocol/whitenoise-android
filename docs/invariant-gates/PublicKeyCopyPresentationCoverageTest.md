# PublicKeyCopyPresentationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/PublicKeyCopyPresentationCoverageTest.kt)

## Invariant

A person profile shows its public key once, completely and copyably, and every compact public-key label on a person route copies the complete canonical key on its own tap, never a shortened or grouped label. A tap in the key's touch margin, on the name above it, keeps the row's own action, so the profile switcher switches.

## Owning primitive or boundary

`CopyableFullPublicKey` in `ui/settings/FullPublicKey.kt` and `PublicKeyCopyText` in `ui/common/PublicKeyCopy.kt`
