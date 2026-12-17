<!-- legacy-sha256: none -->

1. [ ] **FIND-025 — Mention labels in global message search snippets** — In Chats, open global search and search for a word in a sent group message that also contains an `@` mention (and try a filter-only search matching that message).
    Check a message whose search window clips partway through a mention, and switch to another signed-in account with a different contact nickname for the mentioned member.
    → **Expected:** Complete mentions in the snippet show the current account's resolved member name (or a short public key while loading) instead of a raw npub, cut mentions stay abbreviated, and the bold match highlight stays aligned on the matched word.
