# QuantumSafeUiCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/QuantumSafeUiCoverageTest.kt)

## Invariant

Settings displays its quantum-safe readiness badge only for a published operated `0x0020` slot with a non-empty account PQ key and dismisses its dialog immediately if readiness clears; Key Packages surfaces current device slots with Quantum-Safe first, excludes active current slots from other published entries, and labels relay history authoritatively; Chat and Group Info render the quantum-safe footer and upgrade notices they are given (which chats get the footer is `ChatEncryptionStatusTest`'s rule); Developer Tools answers how the chat is encrypted before its technical details (quantum-safe, standard or unavailable), keeps that answer independent of the required components listed, never carries it to another chat, account or runtime, and renders readable MLS component names with lowercase hex IDs; and user-facing English copy uses quantum-safe terminology.

## Owning primitive or boundary

`state/DeviceSecurityStatus.kt`, `ui/settings/SettingsQuantumBadge.kt`, `ui/settings/KeyPackagesPresentation.kt`, `ui/settings/KeyPackageSlotCards.kt`, `ui/group/ChatEncryptionStatus.kt`, `ui/group/GroupInfoScreen.kt`, `ui/group/MlsRequiredComponentDisplay.kt`
