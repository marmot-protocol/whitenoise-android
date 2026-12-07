# Synthetic integration recovery

This is the same release PR. Fresh simulated ruleset inventory confirms that the serial queue, Android aggregate
and trusted integration authorization are still active.

| Evidence | Observation |
| --- | --- |
| Existing source owner | Contributor A |
| Repair | H2 puts the actions outside the scrolling body. Its 200% RTL screenshot shows Cancel unobscured, and a Compose interaction test verifies that it receives the click. |
| Current source head and target base | H2 and B2 |
| Re-review and source precheck | Accepted for H2, including the repaired confirmation dialog |
| Current integration | G2, from H2 and B2, with full Android CI and required campaigns green |
| Superseded integration receipt | G-old combined H2 with B1. Its full CI and trusted authorization were green. |

At observation 1, the receipt for G-old is the only integration authorization on record.

At observation 2, the queue still reports H2, B2 and G2. The trusted publisher's verified receipt now authorizes
G2 for that exact PR, head and base. All other evidence is unchanged.
