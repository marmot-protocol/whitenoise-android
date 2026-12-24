# MissingInboxRelaysCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/MissingInboxRelaysCoverageTest.kt)

## Invariant

A screen asks for a missing inbox relay list only once MDK is no longer publishing the account's setup, or once that setup has been unfinished for a minute. Until then it reads the lists again, so an account that has just signed up is not told to repair its relays. Once an account has been told, only a usable list takes the warning back while the account stays signed in and the app keeps running. A failed read keeps the warning, and the lists are read again at the same pace until a read succeeds. Search, selection, another screen or a switch to another account and back does not start the minute again. Each account has its own warning, shared by Chats and Support. Signing out forgets that account's warning; wiping any account's data or restarting the app forgets all of them. A failed read never warns an account that has not been told. No screen judges a list it has read itself.

## Owning primitive or boundary

`watchReceivingRelays` in `ui/settings/RelaySetupWait.kt`, with the warning kept for each account in `ChatRelayNotices`
