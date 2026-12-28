# NostrGitCardParsingTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/nostr/NostrGitCardParsingTest.kt)

## Invariant

A Git link is offered for Copy only when pasting it unquoted into a shell cannot run anything but `git`: plain URL characters only (an allowlist, so no expansion, globbing or command boundary), no option-like user name, and a plain path with no query or fragment for git transports. Other https links can only be opened behind a confirmation.

## Owning primitive or boundary

`ui/conversation/nostr/NostrGitLinkSafety.kt` `isShellSafeGitLink` and `isCopyableCloneAddress`, `NostrGitCard.kt` `gitCardLinks`, the reader Copy action in `NostrEventViewers.kt`
