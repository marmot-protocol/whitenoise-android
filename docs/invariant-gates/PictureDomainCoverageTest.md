# PictureDomainCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/PictureDomainCoverageTest.kt)

## Invariant

Every production avatar-loader call names its worker domain, and every generic avatar row, contact row or group header given a picture URL names that picture's domain, every production photo-editor inspection, preview and render names its draft's shared outgoing or a single-use domain, every outgoing domain is made by `MediaTrustDomain.outgoing`, keyed by account, conversation and draft, which production code calls only from `OutgoingDraftRegistry`, the draft policy, and no production code passes a decoding loader function by reference, so no picture silently falls back to a shared or a mistaken worker; every production call that can download a picture also names its permission, `allowRemoteFetch`, which is null only where no chat has a say, so no queued download can outlive the chat it was asked for; a group's URL picture never reaches the public-profile worker.

## Owning primitive or boundary

`core/AvatarImageLoader.kt`, `core/GroupAvatarImageLoader.kt`, `core/PrivateContactAvatarLoader.kt`, `core/PicturePermission.kt`, `ui/common/Avatar.kt`, `ui/chats/newchat/ChatFlowComponents.kt` `ContactRow`, `ui/group/GroupDetailsHeader.kt` `GroupDetailsHeader`, `media/MediaTrustDomain.kt` `outgoing` and `media/OutgoingDraftRegistry.kt`
