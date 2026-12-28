# NotificationIdentityImageCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/NotificationIdentityImageCoverageTest.kt)

## Invariant

Every rich message card uses the native conversation template with one shared conversation identity picture through first post, enrichment, private contact pictures and live-card rewrites. That picture is the one the chat row shows (a peer's private contact picture, else MDK's stored picture), and a Direct Share refresh keeps it on the card's shortcut. No snapshot holds a private picture: a direct chat, including one MDK reports as a group, records its peer, and each card and shortcut write applies the peer's choice current at that moment. A cleared choice shows what the chat row shows, the public picture or its stored copy from an active or archived row or from the copy the late refresh decoded for that row, and the monogram only without any of them or behind the app lock. A Save or Clear retires only that contact's private pixels, so the stored copy stays decoded. Each group row shows its member's own picture or initials, never the group picture, and a reaction card shows who reacted, with their private picture when chosen. A group card carries no large icon on its first post, with carried history or after a rewrite, whether or not its shortcut was published: the conversation shortcut alone draws the group picture, so Android has no second copy to draw beside the message. The late picture refresh fetches only through loaders, which start nothing while the app lock shows. Groups keep their native actions and conversation classification, the identity shortcut is published before the single first post, and redacted and hidden-preview cards carry no picture and keep only the generic shortcut.

## Owning primitive or boundary

`notifications/NotificationIdentityImage.kt`, `LocalNotificationPresenter` and `state/PreWarmedNotificationAvatars.kt`
