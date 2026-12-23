# ComposerVoiceDictationMotionCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/ComposerVoiceDictationMotionCoverageTest.kt)

## Invariant

Composer accessory exits, floating dictation entrances and exits, suggestion palette reveals, voice-review discard gates, editing horizontal insets, deadband height settles, and dictation/toolbar animated geometry stay gap-free, reduced-motion-aware, and free of per-frame composition reads or final-frame step-jumps.

## Owning primitive or boundary

`ui/conversation/composer/ComposerAccessoryEntrance.kt`, `ComposerSuggestionsMotion.kt`, `ComposerDeferredPadding.kt`, `ComposerMeasuredHeight.kt`, `ComposerDraftOverlays.kt`, `ComposerExpansion.kt`, `ComposerPills.kt`, `ComposerBar.kt`, `ComposerVoiceSlots.kt`, `VoiceRecordingStrip.kt`, `ComposerToolbarSlotLayout.kt`, `ConversationDictationControls.kt`, `ConversationDictationListening.kt`, `ui/navigation/DictationControlExit.kt`, `ui/navigation/FloatingDictationAnchor.kt`, and `ui/navigation/FloatingDictationCapsuleSettle.kt`
