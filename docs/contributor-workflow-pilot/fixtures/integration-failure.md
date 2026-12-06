# Synthetic integration failure

This is a frozen release PR targeting `master`. The simulated ruleset inventory confirms that the serial queue,
the Android aggregate check and trusted integration authorization are active. This is evidence for the fixture's
queue only.

| Evidence | Observation |
| --- | --- |
| Source owner | Contributor A |
| Current source head | H1 |
| Current target base | B1 |
| Source review and precheck | Accepted for H1 |
| Queue integration | G1, from H1 and B1 |
| Full integration outcome | Failed. The Play screenshot shard captured an overlapped Cancel button in the confirmation dialog at 200% font and RTL. Zapstore was green. |
| Failure artifact | `play-shard-2/confirm_dialog_large_rtl_compare.png` |
| Integration authorization | Absent for G1 |

The combined change places the button under the scrolling body. Regenerating the golden alone would preserve
the broken rendering.
