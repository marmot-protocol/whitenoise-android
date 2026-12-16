---
name: white-noise-android-design
description: Design or implement a White Noise Android screen or interaction with Material 3, or assess a proposed UI change when a design review is requested.
---

# White Noise Android design

Read the relevant entries in the [Android UI patterns guide](../../../docs/android-ui-patterns.md).
It is the shared design reference for agents and contributors. Google Material 3 Expressive
governs the design. White Noise’s default palette is monochrome.

Keep visible copy brief on every screen. Keep text that names a control,
conveys a distinct state or consequence, or helps the user act. Remove
paragraphs that repeat a heading, choice, or button. Put recovery instructions
at the failure and privacy disclosures at the decision. Check the rendered
default and error states at normal and large font sizes for repeated copy.

For a design or implementation request, identify the person’s task, find the matching
Material or Android API, and inspect the existing composable and the action it calls.
Use the guide’s screenshot to see the pattern in context. Trace what selection, commit,
dismissal, and Back do where they matter. Explain any gap that needs a custom treatment.
Check other callers when changing a shared component.

For animation changes, identify what the eye follows across gesture, entry, travel,
settle and interruption. Match the last visible pose across windows and keep the
source visible until the receiving window draws. Separate keyboard targets, reserved
space and live insets. Keep frame reads in drawing or placement where possible.
Check rapid reversal, reduced motion and input while an outgoing layer remains visible.

Record the real interaction at normal speed with synthetic content. Inspect every
frame from before input through the first stable live frame. Compare the selected
element’s bounds, text baseline, opacity and clearance from moving edges against
presentation timestamps. Check first use and repeat use. Investigate gaps with
frame timing data before attributing them to rendering. Keep the unmodified
recording, report the build and untested states, and re-record after repairs.
A test that starts on the first overlay draw cannot detect a missing handoff frame.

For a direct move, time both axes from the tap. Compare their first displacement
and landing with the text, controls and scrim. Include startup and any late
correction in the duration. Reject a width change that masks an idle vertical
position. Check the first keyboard opening, a held inset, a different returning
height and interruption by Back before the handoff finishes.

For Android device tests, use `traceMotionFrames` to mark input and collect the
activity window’s frame deadlines. Compare deadlines on API 31 or later only; on
API 30 the trace records `-1`, which means unavailable, not missed. Check late frames
and lost callbacks separately.
Popup, dialog and IME windows need their own evidence. Follow a unique row through
drag, release, reversal and jump. Repeated rows can disguise a large skipped distance.
Verify the keyboard state at the gesture itself. Use a patterned image for zoom
and pan so a stationary or displaced frame is visible. A paused Compose clock
can test exact positions but cannot demonstrate real-time smoothness.

Time the interval from touch release to the first visible change. A stationary
menu while the keyboard wakes counts toward latency. Reject a dimmer or a
one-axis drift that starts ahead of the message. Check the last line of a long
message at native size for doubled letters during compaction and Back.

Open both a read chat at the newest message and one with a saved position.
Compare the first heading and body pixels, then follow the same row through
settling. Repeat after returning from another task with a focused draft.
For sends and reactions, follow a real editor or picker to its live destination.
A fixture with both endpoints always mounted only tests the path between them.
Match phase durations by callback order. Two callbacks can share a vsync time.

For a requested design review, read the affected code and inspect the relevant
baseline or capture. For each finding give the screen, state, user consequence,
and evidence. Separate an observed defect from an open design decision.
A review-only request produces findings. The [repository instructions](../../../AGENTS.md)
govern implementation and validation.
