# GroupSystemEventJsonBoundsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/core/GroupSystemEventJsonBoundsTest.kt)

## Invariant

Raw group system JSON reaches org.json only when it uses the strict JSON lexical subset outside strings and stays within the size, depth and collection limits; agent-operation payloads pass the same scanner with a depth-only bound.

## Owning primitive or boundary

`core/GroupSystemEventJson.kt` bounds scanner and `core/AgentOperationPresentation.kt`
