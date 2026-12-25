<!-- legacy-sha256: none -->

1. [ ] **FIND-025 — Mention labels in global message search snippets** — In Chats, open global search and search for a word in a sent group message that also contains an `@` mention (and try a filter-only search matching that message).
    Send a message starting with a member mention followed by `mention snippet verification ping`, then search for that phrase.
    Switch to another signed-in account with a different contact nickname for the mentioned member.
    Send a message starting with a long-named member mention followed by `trail just beyond the bend by the stream`, search for `trail`, and repeat at several window widths, including a narrow split-screen window.
    Send a message with a member mention followed by `x interpretation at dawn`, search for `interpretation`, and narrow the window until the word barely fits one line.
    Repeat at 200% font scale in a narrow window. Use a long member nickname and search for `trail` in a message starting with the mention followed by `the little hill is still a small trail just beyond the bend by the stream this afternoon`.
    Send a long message without a mention (for example, `We can meet at the station in the morning, walk over the bridge by the mill and then follow the river trail`), and search for `trail` in Global Search at 100% and 200% font scale in both a normal and a narrow window.
    Turn on TalkBack, and in a narrow window focus the results from the earlier steps for `trail` (the message without a mention) and for `interpretation` (the message with a mention).
    → **Expected:** The Messages row shows the current account's resolved member name or a short public key while loading, including when the window originally started inside the mention. Right-clipped mentions stay abbreviated, and the bold highlight covers the matched phrase.
    When the wide nickname would fill the available space, its line can end in an ellipsis while `trail` stays visible in bold on the second line.
    A matched word that fits on one line is never cut through: it shows whole in bold, on a line of its own when the second line would otherwise end inside it, without the text after it when an ellipsis would not fit beside it, while a longer matched phrase that needs two lines keeps the two-line preview.
    For the message without a mention, the row shows `trail` whole and in bold, on a line of its own when the text before it fills both lines; the text before the match may end in an ellipsis.
    TalkBack reads each preview once from start to end without splitting a word. It reads the text after the match even when that text is not visible, and reads the member by name.
