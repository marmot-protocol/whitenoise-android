# TrustedSuggestionSourcesTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/TrustedSuggestionSourcesTest.kt)

## Invariant

Trusted people suggests the other member of every direct chat in the account's complete chat list, not only of those in the loaded chat-list window. Only a failed read of the list, or of a chat that is or may be direct, is reported as missing suggestions. A direct chat whose first member list holds only this account is read again after the retry delay, even when another chat's list arrives in between. Leaving the screen or binding the account again during that delay does not block later reads of the chat, or drop a chat-list retry that came due meanwhile. A second screen leaves that second read to the first, and takes it over if the first is left. If that first list with only this account arrives while a chat-list retry from a failed read is already waiting, the retry waits the full retry delay again. When a read's result is discarded because another chat's member list changed during the read, the read runs again. A screen waiting for that read keeps waiting and does not report missing suggestions. `TrustedPeopleScreenBehaviorTest` checks an older chat on the screen itself.

## Owning primitive or boundary

`ui/settings/TrustedSuggestionSources.kt` `rememberTrustedSuggestionSources`
