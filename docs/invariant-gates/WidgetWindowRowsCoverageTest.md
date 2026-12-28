# WidgetWindowRowsCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/widget/WidgetWindowRowsCoverageTest.kt)

## Invariant

Each widget account uses one native snapshot of the widget capacity in the selected Recent or Unread view. Manual reminders count, rows contain no preview, and all-account mode retains the top rows across all included accounts.

## Owning primitive or boundary

`widget/WidgetWindowRows.kt` and `widget/ConversationWidgets.kt`
