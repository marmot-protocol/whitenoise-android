# DeviceLinkAuthCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/devices/DeviceLinkAuthCoverageTest.kt)

## Invariant

Approving an incoming device link, starting a new link or move (from Settings, the post-sign-in offer, the chat-list reminder, or Try again), removing a linked device, and repairing a device link each require fresh Keystore `CryptoObject`-bound strong biometric or device-credential verification (`AUTH_BIOMETRIC_STRONG or AUTH_DEVICE_CREDENTIAL`) whenever a screen lock is configured, proceed directly without demanding a screen lock when none is configured (#5102), reject forged ciphers, unknown result types, and every `BIOMETRIC_ERROR_*` on enrolled devices, cancel pending challenges on `ON_STOP` and disposal, and never block returning to view an already-in-progress link. Every unlock outcome other than success leaves a visible reason: cancel, lockout, timeout, an unavailable sensor, a failed key check and a stop that finds the prompt still open each name their own message on the approval page (announced politely, and kept across a recreated activity) and are reported by the start flows' gate. A finished approval unlock survives competing requests for the same request and emoji while the app stays open, and leaving the app locks it again with a note saying so (#6219).

## Owning primitive or boundary

`ui/devices/DeviceLinkAuthGate.kt`, `ui/devices/DeviceLinkConsent.kt`, `ui/devices/DeviceLinkConsentLock.kt`, `ui/devices/DeviceLinkOffer.kt` and `ui/devices/LinkedDevicesRoute.kt`
