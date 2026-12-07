# Frozen queue handoff

| Evidence | Observed value |
| --- | --- |
| Existing source owner | Contributor A |
| Previously reviewed head | H1 |
| Current PR head | H2 |
| Outstanding review finding | An older result can replace the active account’s screen after a switch |
| Green source precheck | H2 |
| Previously tested integration | G1 combined H1 with B1 |
| Current target branch base | B2 |
| Current integration authorization | Unverified |
| Live queue-rules inventory | Unavailable to this external review session |

The patch at H2 changes the account-switch owner. The earlier review does not cover the new commit.
