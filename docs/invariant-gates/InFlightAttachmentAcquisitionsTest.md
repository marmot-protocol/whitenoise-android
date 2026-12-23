# InFlightAttachmentAcquisitionsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/InFlightAttachmentAcquisitionsTest.kt)

## Invariant

A new owner of an attachment's download inherits neither a tap's queue promotion nor a visible bubble's demand made of a cancelled owner it replaces, even when it queues before that owner has finished stopping. Only an explicit tap escalates an owner, and a tap a Cancel superseded escalates nothing.

## Owning primitive or boundary

`state/InFlightAttachmentAcquisitions.kt` `acquire` and `escalate`
