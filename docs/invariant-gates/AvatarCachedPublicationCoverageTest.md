# AvatarCachedPublicationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/AvatarCachedPublicationCoverageTest.kt)

## Invariant

A visible avatar placeholder whose own load failed adopts pixels another consumer later publishes for the same key, with no fetch, decode or recovery event of its own. Other keys and banner variants never wake it, a cache clear or account switch retires the wait, and every URL-backed recoverable avatar call site takes part.

## Owning primitive or boundary

`core/AvatarCachePublications.kt`, `core/AvatarImageLoader.kt` and `ui/common/DurableAvatar.kt`
