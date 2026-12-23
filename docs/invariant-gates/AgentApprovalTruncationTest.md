# AgentApprovalTruncationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentApprovalTruncationTest.kt)

## Invariant

Approval choices whose rendered label or fallback id exceeded the parser cap record `labelTruncated` and remain disabled and non-submittable in `AgentApprovalCard`, preventing hidden trailing scope text from being approved blindly while intact choices retain normal behavior.

## Owning primitive or boundary

`core/agent/AgentItem.kt`, `core/agent/AgentItemSanitizer.kt`, `core/agent/AgentItemBodyParser.kt`, `ui/conversation/agent/AgentApprovalCard.kt`
