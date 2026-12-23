# PeerKeyReadRecoveryCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/PeerKeyReadRecoveryCoverageTest.kt)

## Invariant

Every production-source `peerPqKeyAlerts` call or reference across all non-test flavor source sets stays pinned to its two owning funnels (`readPeerKeyAlerts` and `resolvePeerKey`); both invite and header/profile peer-key observers coalesce strictly in-flight reads per `(owner, revision)` without caching settled outcomes, check `peerKeyRuntimeReady` (`marmotOrNull()` and current `peerKeyOwner`) before accepting `result.isSuccess`, retry only typed transient native/timeout/connect failures while propagating JVM `Error`s, announce checking/failure copy with `LiveRegionMode.Polite` per `when` branch, require explicit `keyCheck`/`retryKeys` on `InvitationActions`, read explicit `WindowInsets.navigationBars` and `WindowInsets.ime` bottom insets via `inviteBottomInsetLayout` to apply full non-clamped `.padding(bottom = bottomInsetDp)` directly on `PinnedBottomActionLayout` (never below the keyboard edge) while dismissing the keyboard and deferring compact invite controls when remaining height cannot fit them, gate `.fadingVerticalScroll()` on `scrollableHeader`, zero `effectiveGap` when header height is 0, and cap `InvitationActions` height below `FocusedMessageScaffold`'s measured `LocalConversationTopBarHeightPx`.

## Owning primitive or boundary

`state/PeerKeyReadResult.kt` (`readPeerKeyAlerts`, `readPeerKeysWithRetry`, `peerKeyRuntimeReady`, `isRetryablePeerKeyReadError`), `state/PeerKeyChanges.kt` (`PeerKeyChanges.readAlerts`), `ui/conversation/InviteKeyCheck.kt`, `ui/conversation/InvitePreview.kt`, `ui/conversation/messages/ActionMenuBackdropBlur.kt`, `ui/common/PeerKeyWarning.kt`
