<!-- legacy-sha256: none -->

1. [ ] **FIND-028 — On-device searches follow typing from the first letter** — In chat list search, type one letter and look, type the rest of a word at normal speed, clear it and type quickly, then delete letter by letter. Repeat in Find in chat (inside a chat with a long history), people search (New message, New group, Add members), and sticker pack search (composer, More, Stickers, Sticker packs).
    Type a word and change it to a different word before results appear.
    Type a letter and close the search at once, then reopen it and type one letter; in Find in chat, also go back to the list and open another chat.
    With two signed-in accounts, type in people search, leave, switch accounts, and open people search again.
    Turn on airplane mode and repeat people search and sticker pack search.
    → **Expected:** Results for one letter appear without a noticeable wait. While typing, results follow the text without the field stuttering, and the final results always belong to the text in the field. In chat list search, Find in chat and sticker pack search, the list does not flash empty between letters; in people search, someone found only by the on-device search may disappear and reappear after each letter. Nothing from a closed search, another chat, or another account appears. Airplane mode gives the same on-device results. Sticker pack search typing starts no relay sync, and people search by cached name starts no directory or NIP-05 lookup until you tap; the profile lookup for a typed npub or public key is unchanged.
