# QuantumSafeUiCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/QuantumSafeUiCoverageTest.kt)

## Invariant

Settings displays its quantum-safe readiness badge only for a published operated `0x0020` slot with a non-empty account PQ key and dismisses its dialog immediately if readiness clears; Key Packages surfaces current device slots with Quantum-Safe first, excludes active current slots from other published entries, and labels relay history authoritatively; Chat and Group Info show the quantum-safe footer only when MDK reports post-quantum encryption for the active chat on screen, whether it was created that way or upgraded, plus upgrade notices, even with Developer mode off; Developer Tools answers how the chat is encrypted before its technical details from the same MDK status (quantum-safe, standard or unavailable), never infers it from required components such as Identity Proof v3 or Group ReInit, never carries it to another chat, account or runtime, and renders readable MLS component names with lowercase hex IDs; and user-facing English copy uses quantum-safe terminology.

## Owning primitive or boundary

`state/DeviceSecurityStatus.kt`, `ui/settings/SettingsQuantumBadge.kt`, `ui/settings/KeyPackagesPresentation.kt`, `ui/settings/KeyPackageSlotCards.kt`, `ui/group/ChatEncryptionStatus.kt`, `ui/group/GroupInfoScreen.kt`, `ui/group/MlsRequiredComponentDisplay.kt`
