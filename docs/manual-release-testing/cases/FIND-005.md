<!-- legacy-sha256: 1b51c7c432d0643547fa5106256a75c4a1dfec31e3e562f3c2bdeeba5416357f -->

1. [ ] **FIND-005 — Search by Nostr identifier** — Copy Bob's valid `npub` and tap Paste in New Message, Add Member and New Group search.
    Also exercise public identifier fields.
    Repeat with clipboard access allowed and GrapheneOS Paste only.
    In Chats search, paste the key of a test profile with a published name and picture, no existing DM, and no cached metadata.
    Repeat with a valid key that has no published profile.
    Change the last character of the valid `npub` to `a`, or to `c` if it already ends in `a`, and search again.
    Then search for a known NIP-05 address and an unknown name at the same domain, tapping Look up on the domain each time.
    For the cancellation check, use a test NIP-05 endpoint that can hold its response.
    Tap Look up, wait for the endpoint to receive the lookup, replace the query with text that matches a known chat, then release the response. → **Expected:** Allowed access inserts on one tap with no system menu.
    Denied access offers the trusted system Paste action and inserts only after choosing it.
    Bob resolves locally and the correct profile or direct chat opens when selected.
    Paste never starts a conversation or adds a member automatically.
    The Chats search preview is tappable immediately, fills in the name and picture as they load, and copies the full key when its abbreviation is tapped.
    A key without metadata keeps the Open profile fallback.
    If the account follows the person, the preview uses the same avatar frame as the message search results.
    A known canonical DM still opens the existing chat.
    The bad checksum shows the inline invalid-key message.
    A tapped NIP-05 lookup shows loading and then the matching profile or chat, or an inline error for the unknown name.
    The matching chat stays visible after the delayed response, with no identifier preview or error from the old query.
