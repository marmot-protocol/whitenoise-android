# TrustedSuggestionSourcesTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/TrustedSuggestionSourcesTest.kt)

## Invariant

Trusted people suggests the other member of every direct chat in the account's complete chat list, not only of those in the loaded chat-list window. Only a failed read of the list, or of a chat that is or may be direct, is reported as missing suggestions.

## Owning primitive or boundary

`ui/settings/TrustedSuggestionSources.kt` `rememberTrustedSuggestionSources`
