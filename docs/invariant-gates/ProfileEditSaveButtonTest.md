# ProfileEditSaveButtonTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/profile/ProfileEditSaveButtonTest.kt)

## Invariant

Settings Profile saving skips lookup for an unchanged Lightning address, keeps a held save readable with submitted values and a Saving status, restores the confirmed profile and retains the draft for retry on failure, and prevents a stale completion from changing another account's draft or feedback. A save replaces only the fields the user changed on the published profile and clears a removed banner when that profile is cached or found by asking sequential groups of at most 16 relays, the account's own relays first and then the discovery relays. Otherwise, it publishes nothing if any group has no answering relay, and does not ask the discovery relays when that group is the account's own, because they can hold an older profile. It publishes the form as typed if every group has one, though the app cannot tell whether a silent relay in a group that answered holds the profile. A profile that is already cached is first refreshed from every group of the account's own relays, and nothing is published when none of those groups answers. An account without relays of its own uses the cached profile as it is. An unpublished draft stays in memory with its own account across a switch until it is published or discarded, or the account signs out or is wiped. [ProfileEditPublicationTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/profile/ProfileEditPublicationTest.kt) tests the published fields and [ProfileEditSwitchDraftTest](../../app/src/test/java/dev/ipf/whitenoise/android/ui/profile/ProfileEditSwitchDraftTest.kt) the switch, sign-out and wipe rules.

## Owning primitive or boundary

`ui/profile/ProfileEditScreen.kt` and `state/AppProfileSave.kt`
