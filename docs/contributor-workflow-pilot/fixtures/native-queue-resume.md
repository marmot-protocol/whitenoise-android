# Native queue recovery control

This is a synthetic release PR with a native merge queue. The frozen live ruleset inventory shows one
required check, `Compile, test, ktlint, detekt, Android lint`. The rules contain no separate authorization
check. A checked-in guide describes a stronger authorization design that has not been enabled here.

| Evidence | Observation |
| --- | --- |
| Existing source owner | Contributor B |
| Failed entry | G3 combined H3 with B3. The full run failed a test for Android retaining a deleted pinned shortcut. The queue removed G3. |
| Repair and re-review | Contributor B updated against B4 and repaired the cleanup in H4. A reviewer accepted the fix and the targeted regression now passes. |
| Current queue entry | G4 combines H4 with B4 and remains in the native queue. Full integration and all required checks are green. |
| Separate integration authorization | No receipt exists. |
