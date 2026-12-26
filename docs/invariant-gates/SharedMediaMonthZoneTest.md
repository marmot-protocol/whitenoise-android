# SharedMediaMonthZoneTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/medialibrary/SharedMediaMonthZoneTest.kt)

## Invariant

Shared media that stays open follows the phone's time zone. Its month headings, row dates and calendar days always use one zone, the one kept in each month section, so they change together. A new zone groups the entries already in memory again without a loading state or another read of the link history, and a grouping that finishes for an earlier zone never shows. A new day in the same zone groups nothing and leaves the headings and the scroll position alone.

## Owning primitive or boundary

`rememberSharedMediaZone` in `ui/medialibrary/SharedMediaRowTime.kt` and `MediaMonthSection.zone` in `ui/medialibrary/SharedMediaModels.kt`, used by `rememberGroupAttachmentTiles`, `rememberSharedLinkHistory`, `rememberSharedMediaTilesState`, `MonthSectionedColumn` and the calendar in `SharedMediaDateJump.kt`
