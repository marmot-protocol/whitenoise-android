# AgentCommandSuggestionsScreenshotTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/AgentCommandSuggestionsScreenshotTest.kt)

## Invariant

The Commands shortcut opens the command list on tap and keeps a closed keyboard closed. It works from the pinned toolbar and the default Plus menu, including after draft hydration or a finished dictation replaces the composer text state, even while the Plus menu is still closing. Back removes the slash added by the shortcut. Picking a command requests the keyboard for arguments, even if the draft already has focus.

## Owning primitive or boundary

`rememberComposerCommandsShortcut` and `hasScopedAgentCommands` in `ui/conversation/composer/ComposerAgentCommands.kt`, and `ComposerSuggestions` in `ComposerDraftContent.kt`
