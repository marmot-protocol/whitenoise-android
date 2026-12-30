# StillPngPhotoQualityTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/StillPngPhotoQualityTest.kt)

## Invariant

Before sending a PNG, the app reads up to its pixels, stopping 8 MiB into the file, to tell whether the image is still or animated. A still PNG follows the chosen photo quality whenever its pixels start within the first 8 MiB, including when a color profile or other metadata comes first. An animated PNG keeps its animation at every quality even when its pixels start far into the file, and the app removes private text from both still and animated files. When the pixels start past the 8 MiB limit, the app keeps the original PNG.

## Owning primitive or boundary

`sniffImageAnimationStatus` in `media/PngAnimationSniff.kt`
