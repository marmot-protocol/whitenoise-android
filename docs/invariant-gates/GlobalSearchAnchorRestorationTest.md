# GlobalSearchAnchorRestorationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/GlobalSearchAnchorRestorationTest.kt)

## Invariant

Fresh-query resident name matches stay available while message results load; a pending same-dataset return retains its saved viewport.

## Owning primitive or boundary

`ui/chats/GlobalSearchAnchorRestoration.kt` and `ui/chats/ChatsScreen.kt` staged search
