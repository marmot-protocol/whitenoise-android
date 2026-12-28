# TtsMessageJumpCursorCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/tts/TtsMessageJumpCursorCoverageTest.kt)

## Invariant

A read-aloud message jump carries the message it was chosen on and moves only if that message is still playing, checked under the controller lock that speech completion holds; a stale jump leaves playback, history paging and the edge state unchanged, and a matching one moves once and still pages at either edge.

## Owning primitive or boundary

`audio/tts/TtsMessageCursor.kt`, the `TtsHistorySession` message jumps and the `TtsTransportBar` message menu
