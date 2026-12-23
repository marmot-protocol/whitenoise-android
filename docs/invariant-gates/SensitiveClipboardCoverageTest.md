# SensitiveClipboardCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/SensitiveClipboardCoverageTest.kt)

## Invariant

A secret copied to the clipboard is marked sensitive and removed about a minute later by scheduled work that outlives the screen and the process, unless the clipboard readably holds something the user copied since (an unreadable clipboard is cleared); a later secret copy restarts the deadline; no other code writes a sensitive clip. The companion `SensitiveClipboardTest` owns the flag, the deadline and its restart.

## Owning primitive or boundary

`ui/common/Clipboard.kt` `copySensitiveToClipboard`
