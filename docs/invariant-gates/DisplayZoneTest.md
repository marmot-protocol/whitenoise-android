# DisplayZoneTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/DisplayZoneTest.kt)

## Invariant

Every time or date on an open page follows the phone's time zone. When the time zone changes, each label updates without reopening the page and matches the text the page shows when reopened in the new zone. This rule covers message bubbles, message details and reports, edit history, kept messages, profile last message, stored attachments, photo viewer date, Nostr event cards, and notification profile times.

## Owning primitive or boundary

`rememberDisplayZone` in `ui/common/DisplayZone.kt`
