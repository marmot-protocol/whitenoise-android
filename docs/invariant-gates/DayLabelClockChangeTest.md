# DayLabelClockChangeTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/DayLabelClockChangeTest.kt)

## Invariant

A relative day label that stays on screen is worked out again when the date, clock or time zone changes. This covers the heading above a row, the pinned date and the attachment library headings.

## Owning primitive or boundary

`DateTimeFormatState.wallClockRevision` in `core/DateTimeFormats.kt`, read by `rememberDaySeparatorLabel` and `rememberStickyDayLabelState` in `ui/conversation/ConversationRows.kt` and by the attachment library in `ui/chats/GlobalAttachmentBrowser.kt`
