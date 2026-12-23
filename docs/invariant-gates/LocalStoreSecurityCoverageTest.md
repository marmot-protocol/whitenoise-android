# LocalStoreSecurityCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/LocalStoreSecurityCoverageTest.kt)

## Invariant

Private contact nicknames, notes, contact pictures, chat folders, notification profiles, member mutes, hidden message ids, and finalized voice drafts stay encrypted at rest via Android Keystore AES-256-GCM with one-way legacy migration; device-link offers, notification profiles, member mutes, hidden message ids, and remote-signer records reconcile synchronously through `accountResidueStores` and wipe fallback; widget observer errors guard raw throwable logging with `BuildConfig.DEBUG`; identity import clipboard clearing normalizes `nostr:` and URI clips; and secret-bearing export, agent question, and encoded `AgentRequestEvent` models redact secrets in `toString()` while preserving wire serialization.

## Owning primitive or boundary

`state/ContactDetailsSecureStore.kt`, `state/ContactPictureStore.kt`, `state/ChatFolderSecureStore.kt`, `notifications/NotificationProfilePreferences.kt`, `state/MemberMutePreferences.kt`, `state/MessageHidePreferences.kt`, `audio/VoiceDraftStore.kt`, `state/AccountResidueStores.kt`, `widget/ConversationWidgets.kt`, `ui/profile/AddIdentitySheet.kt`, `ui/settings/KeyExportWrite.kt`, `core/agent/AgentItem.kt`, `core/agent/AgentRequest.kt`
