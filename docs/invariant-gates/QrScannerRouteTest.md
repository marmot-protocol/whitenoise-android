# QrScannerRouteTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/qr/QrScannerRouteTest.kt)

## Invariant

Closing retires camera and scan ingress before the decorative exit; late scan results cannot deliver again.

## Owning primitive or boundary

`ui/qr/QrScannerSheet.kt`
