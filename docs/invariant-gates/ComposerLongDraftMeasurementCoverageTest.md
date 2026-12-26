# ComposerLongDraftMeasurementCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/ComposerLongDraftMeasurementCoverageTest.kt)

## Invariant

Sizing the composer lays out only as much of a draft as fills the window, so a 75,000 character draft costs no more than one that overflows the screen. A draft of ordinary length is still laid out whole.

## Owning primitive or boundary

`rememberComposerDraftMeasurement`, `composerDestinationTextLayout`, `composerBoundedTextLayout`
