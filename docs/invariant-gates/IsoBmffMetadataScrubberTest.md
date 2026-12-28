# IsoBmffMetadataScrubberTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/IsoBmffMetadataScrubberTest.kt)

## Invariant

An ISO BMFF or QuickTime video reports Scrubbed only after every box the policy names is rewritten in place, including the payload after the flags of each self-contained data reference and QuickTime reference movies (`rmra`), with sizes and offsets unchanged and a second scrub changing nothing; anything it cannot rewrite is refused.

## Owning primitive or boundary

`media/IsoBmffMetadataScrubber.kt` and `media/IsoBoxEditor.kt`
