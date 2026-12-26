# DictationRecoverySightCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/DictationRecoverySightCoverageTest.kt)

## Invariant

The notice about a waiting dictation recording is used up only when the card of exactly this recording was drawn in front of the person for the whole time. In doubt there is one notice too many, never one too few.

The gate is one table. Every row is a state the app can be in while a recording waits in the open chat, and it says what there is of the card and how many notices the next chat owes. Some rows replace the card: a new dictation in the same chat, one that is transcribed, a Retry that runs, the card of a newer recording, unsaved words, a voice note, another page and App Lock. Others leave the card in the composition where nobody can see it: another app, a window over the app, a menu or sheet that leaves the focus, a route that still changes, a page on its way out, a composer that still opens, and a window that cuts the card or its buttons off. The rest end the look too early, also with a screen reader.

A dictation really fails in the real controller, and the landing, the layout of the composer, the card and the sheet over it are those of the app. Every phase the composer can report while a recording waits needs a row, so a new phase fails the gate until someone decides what it does. A new way to hide the card belongs in the table before it belongs in the code.

## Owning primitive or boundary

`RecoverySeenEffect` and `RecoveryCardSight` in `ConversationDictationRecoverySight`, and `canBeSeenNow` in `ConversationDictationControllerLanding`
