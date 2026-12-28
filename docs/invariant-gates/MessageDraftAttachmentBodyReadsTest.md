# MessageDraftAttachmentBodyReadsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/editor/MessageDraftAttachmentBodyReadsTest.kt)

## Invariant

Adding an attachment to a draft reads none of the inline bodies it already holds, also after a revision conflict, replacing or removing one reads at most that one, and reopening the draft still restores every body in order.

## Owning primitive or boundary

`media/editor/MessageDraftRepository.kt` attachment mutations, `MessageDraftGateway.readRevisioned` (`InlineBodies`)
