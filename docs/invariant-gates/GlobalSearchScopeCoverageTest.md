# GlobalSearchScopeCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/GlobalSearchScopeCoverageTest.kt)

## Invariant

Global search chat-name matches and filtered message/attachment scopes (chat type, folder, explicit chats) come from complete account-wide rows, not the bounded Home window; a selected evicted chat stays in scope, an unresolved scope (native membership or participant rosters still resolving) shows loading without running an empty or window-only search, and a scope that fails to resolve (a failed account-wide read, any non-NotReady native error, or rosters that stay missing) shows the existing error state with Retry instead of crashing or loading forever. A single tap opens an off-window source message once its chat resolves, including when another chat changes the retained window during the lookup. Only a current tap can open the message or show the unavailable notice.

## Owning primitive or boundary

`ui/chats/GlobalSearchCompleteScope.kt`, `ui/chats/ChatListNavigation.kt`, `ui/chats/ChatsScreen.kt`
