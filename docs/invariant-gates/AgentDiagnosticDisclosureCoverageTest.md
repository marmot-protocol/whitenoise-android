# AgentDiagnosticDisclosureCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentDiagnosticDisclosureCoverageTest.kt)

## Invariant

A failed agent turn, an error or a warning whose one-line paragraph is clipped opens to its full diagnostic, showing the failure label and diagnostic once each, and Copy details copies exactly that text with its line breaks and without labels, codes or event metadata. A failure with no diagnostic shows no disclosure or copy, and turns that did not fail never open.

## Owning primitive or boundary

`agentActivityExpandable` in `ui/conversation/agent/AgentItemPresentation.kt`, `agentTurnExpandable` and `agentDiagnosticCopyText` in `AgentDiagnostics.kt`, `AgentTurnLine.kt`, `AgentActivityLine.kt` and `AgentCopyDetailsButton` in `AgentActivityDetails.kt`
