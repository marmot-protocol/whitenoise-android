# InviteAccountChatsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/InviteAccountChatsTest.kt)

## Invariant

An invitation counts shared groups and known members over the account's complete chat list, not only the loaded chat-list window. It shows no count before the first complete read, keeps the last complete result for the same account and inviter while reading again, drops it when that read fails, and requests no profiles. The rule is also checked through `rememberInviteTrustContext`, the card's only caller.

## Owning primitive or boundary

`ui/conversation/InviteAccountChats.kt` `rememberInviteAccountChats`
