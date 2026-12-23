# ChatListScrollAvatarCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/ChatListScrollAvatarCoverageTest.kt)

## Invariant

Once the chat list has prepared its rows, drags and flings over the whole list draw each visible row's own stored picture on every frame, with every MDK read held and the display copies on disk retired: rows read row-sized pixels in memory on their first composition. `ChatRowAvatarResidencyTest` covers the worker: scrolling reorders its work without cancelling a fill, it parks when a list is larger than its budget, and it stops when its account, runtime or cache lifetime ends.

## Owning primitive or boundary

`core/ChatRowAvatarPixels.kt`, `state/ChatRowAvatarResidency.kt`, `ui/common/DurableAvatar.kt` and `ui/chats/ChatListAvatarLookahead.kt`
