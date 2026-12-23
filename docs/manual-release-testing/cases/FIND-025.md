<!-- legacy-sha256: none -->

1. [ ] **FIND-025 — Mention labels in global message search snippets** — In Chats, open global search and search for a word in a sent group message that also contains an `@` mention (and try a filter-only search matching that message).
    Send a message starting with a member mention followed by `mention snippet verification ping`, then search for that phrase.
    Switch to another signed-in account with a different contact nickname for the mentioned member.
    Repeat at 200% font scale in a narrow window. Use a long member nickname and search for `trail` in a message starting with the mention followed by `the little hill is still a small trail just beyond the bend by the stream this afternoon`.
    → **Expected:** The Messages row shows the current account's resolved member name or a short public key while loading, including when the window originally started inside the mention. Right-clipped mentions stay abbreviated, and the bold highlight covers the matched phrase.
    When the wide nickname would fill the available space, its line can end in an ellipsis while `trail` stays visible in bold on the second line.
