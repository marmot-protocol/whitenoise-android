# QueuedChatPicturesTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/QueuedChatPicturesTest.kt)

## Invariant

A picture download that waited for its turn contacts the host only while at least one place that asked for it may still have it. Leaving a chat, or being removed from it, while its pictures are queued requests none of them, for sender pictures, legacy group addresses, the encrypted group image, profile pictures and banners, chat rows and the published picture behind a lost private photo, also after the place has left the screen or the chat was deleted. One record is enough: the chat-list row, the group record or the open page, whichever MDK updates first, and a page that closes keeps its last no for the downloads it left behind. A chat that no record knows any more, or not yet, gets none either. The answer outlives the row, a leave of a group nobody else is in, and a new list from MDK: [RetainedChatRowsTest](../../app/src/test/java/dev/ipf/whitenoise/android/state/RetainedChatRowsTest.kt), [ChatPicturesTest](../../app/src/test/java/dev/ipf/whitenoise/android/state/ChatPicturesTest.kt). A place that may still have the same picture keeps a shared download alive and receives it, whichever of them asked first and also when one of them only loads it ahead, and a refused download is no failure: [SharedPictureDownloadTest](../../app/src/test/java/dev/ipf/whitenoise/android/core/SharedPictureDownloadTest.kt). A download that has already started may finish.

The test holds other downloads open so that everything the chat asks for has to wait, because a test that lets the pictures arrive first cannot see this. A request that comes late must not look like none, so [PictureRequestChecks](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/PictureRequestChecks.kt) answers only once no loader and no call into MDK is busy any more. [PictureDomainCoverageTest](PictureDomainCoverageTest.md) makes every new loader call name its permission.

## Owning primitive or boundary

`core/PicturePermission.kt`, `core/AvatarImageRequests.kt` `PictureFlightCallers`, `core/AvatarImageLoader.kt` `skipsFetch` and `preWarm`, `core/GroupAvatarImageLoader.kt` `load`, `core/PrivateContactAvatarLoader.kt` `load`, `state/ChatPictures.kt`, `state/AnsweringChatLists.kt`, `state/RetainedChatRows.kt`, `state/LeavingChats.kt` `withholdDeletedChatPictures`, `ui/common/ChatPicturePermission.kt`
