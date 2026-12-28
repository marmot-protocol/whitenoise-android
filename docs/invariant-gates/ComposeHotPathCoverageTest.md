# ComposeHotPathCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/ComposeHotPathCoverageTest.kt)

## Invariant

Expensive composer, emoji, chat-list and TTS work stays remembered, off the main thread or outside screen composition. Conversation cache revisions reach scoped consumers and lazy transcript rows use shape-specific reuse. An arriving message builds no whole-timeline selection lookup and resolves only its own row's content type. Scroll-frame placement callbacks store coordinates and compute bounds only at gesture time. Collapsed Markdown bubbles compose only the budgeted block/list prefix needed to fill the collapsed viewport and force "Read more" whenever blocks are omitted.

## Owning primitive or boundary

Compose hot paths in the composer, chat list, conversation screen, Markdown renderer and Settings rows
