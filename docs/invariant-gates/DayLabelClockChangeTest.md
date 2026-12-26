# DayLabelClockChangeTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/DayLabelClockChangeTest.kt)

## Invariant

A relative day label that stays on screen is worked out again when the date, clock or time zone changes. This covers the heading above a row, the pinned date, the attachment library headings and the time on shared file, voice and link rows.

## Owning primitive or boundary

`DateTimeFormatState.wallClockRevision` in `core/DateTimeFormats.kt`, read by `rememberDaySeparatorLabel` and `rememberStickyDayLabelState` in `ui/conversation/ConversationRows.kt`, by the attachment library in `ui/chats/GlobalAttachmentBrowser.kt` and by `rememberRelativeTimestamp` in `ui/medialibrary/SharedMediaRowTime.kt`
