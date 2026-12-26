# ColdOpenAvatarFirstFrameCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ColdOpenAvatarFirstFrameCoverageTest.kt)

## Invariant

After a cold start with empty picture memory, the first drawn chat list already shows every stored picture its first rows use: group, direct chat, private contact picture and the first frame of an animated one. They come from one local read and no download. A stored picture that cannot be decoded affects only its own row, and a store that does not answer leaves the list usable once the preparation time is up.

## Owning primitive or boundary

`prepareFirstFrameAvatarPixels` in `state/FirstFrameDurableAvatars.kt`, through the production bootstrap and `ChatsScreen`
