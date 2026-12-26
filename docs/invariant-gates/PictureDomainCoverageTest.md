# PictureDomainCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/PictureDomainCoverageTest.kt)

## Invariant

Every production avatar-loader call names its worker domain, and every generic avatar row, contact row or group header given a picture URL names that picture's domain, every production photo-editor inspection, preview and render names its draft's shared outgoing or a single-use domain, every outgoing domain is made by `MediaTrustDomain.outgoing`, keyed by account, conversation and draft, which production code calls only from `OutgoingDraftRegistry`, the draft policy, and no production code passes a decoding loader function by reference, so no picture silently falls back to a shared or a mistaken worker; every production call that can download a picture also names its permission, `allowRemoteFetch`, so no queued download can outlive the chat it was asked for, and so does every call that makes MDK download one; only the places on a reviewed list load a picture without asking a chat, and a new one fails until it is added there with its reason; every picker row for a person that is given a picture names whose permission it follows, because the chat it opens over says nothing about people of other chats; the shared row of such a picker loads a person's picture in the public-profile worker of the account that looks at it, because MDK is never asked for a profile picture without that account; a group's URL picture never reaches the public-profile worker.

## Owning primitive or boundary

`core/AvatarImageLoader.kt`, `core/GroupAvatarImageLoader.kt`, `core/PrivateContactAvatarLoader.kt`, `core/PicturePermission.kt`, `state/PeopleFromChats.kt` `LookedUpPictures`, `state/AvatarAssets.kt` `requestAvatars`, `ui/common/WhiteNoiseEntityPickerSheet.kt` `WhiteNoisePickerItem.person`, `ui/common/Avatar.kt`, `ui/chats/newchat/ChatFlowComponents.kt` `ContactRow`, `ui/group/GroupDetailsHeader.kt` `GroupDetailsHeader`, `media/MediaTrustDomain.kt` `outgoing` and `media/OutgoingDraftRegistry.kt`
