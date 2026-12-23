# WelcomeSignInPresentationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/onboarding/WelcomeSignInPresentationTest.kt)

## Invariant

The private-key and bunker-link QR controls stay vertically centered on the secure input surface with wrapping help and error text at 200% scale. The bunker-link case also runs in RTL.

## Owning primitive or boundary

`WhiteNoiseSecureInputCenter` in `ui/common/WhiteNoiseTextField.kt`, used by `SignInKeyField` and `RemoteSignerLinkField`
