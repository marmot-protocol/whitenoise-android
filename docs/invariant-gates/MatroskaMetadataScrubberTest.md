# MatroskaMetadataScrubberTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/MatroskaMetadataScrubberTest.kt)

## Invariant

A Matroska or WebM video reports Scrubbed only after every element the policy names is voided or zeroed in place, including deprecated TrackEntry strings and block addition names, and an unknown-size Cluster ends at the first element that cannot be its child, so nothing outside the Cluster is kept unread; frames and sizes stay unchanged.

## Owning primitive or boundary

`media/MatroskaMetadataScrubber.kt`
