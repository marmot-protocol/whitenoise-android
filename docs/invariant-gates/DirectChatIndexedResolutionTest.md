# DirectChatIndexedResolutionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/DirectChatIndexedResolutionTest.kt)

## Invariant

When MDK names a current, active direct chat with a person, only that chat's group details are read. In other cases an active match outranks an archived one. A definite miss allows a new chat without reading ordinary chats. A failed lookup, or a named chat whose state cannot be confirmed, never allows creating a second chat.

## Owning primitive or boundary

`resolveIndexedDirectChat` and `readDirectChatLookup` in `state/DirectChatResolution.kt`, `existingDirectChatFromProvenance` in `ui/chats/newchat/NewMessageDirectChatResolution.kt`
