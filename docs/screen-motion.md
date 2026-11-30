# Screen motion

Use the existing presentation owner for each surface. Launch geometry belongs to the activated control and to the current account, runtime and presentation. Keep it in transient UI state.

## Full screens

Use `SurfaceMotion` for the opening and return timing of anchored surfaces. Read measured controls through `rememberMeasuredControlClick` so a launcher inside a popup and its destination use the same screen coordinates. `SurfaceMorphSource` resolves native landing geometry into the receiving host, and `drawSurfaceArrival` handles the clipped outline and native content reveal. The destination screen owns its content, placement and interaction. The route host owns Back, interruption and when to hand drawing back to the native destination.

For retained Settings and detail routes, use `SettingsPageMorph` through `SettingsRouteMotion` or the existing `SettingsCardMorph` page mode. Pass the actual control bounds using `rememberMeasuredControlClick` or the existing measured Settings launcher. The route owner retains the origin for Back. A later unmeasured entry must retire the earlier origin. When the source has no outlined groups, such as the composer, every destination group grows from that control's bounds at full presence. Chat details and composer settings both grow from the composer outline and fold back into it.

For native full-screen dialog windows, use `MeasuredPlaybackDialog`. It normalizes screen coordinates in the destination window and keeps the window mounted through user dismissal. Toolbar Back calls the surface `dismiss`; its completion removes the caller's route. Forced source/account removal remains immediate and cancels accepted terminal actions.

Keep an explicit geometry-free fallback for external intents, deep links and unavailable or invalid bounds. Use a source rectangle only when the activated control supplied it. A moved or resized destination window invalidates an established origin.

Keep gesture-owned media viewers under their existing dismissal controller. Their thumbnail, pan, pinch and drag owner controls the presentation lifetime.

Chat/list transitions use `rememberConversationRouteTransition` and `ConversationRouteAnimatedContent`. One visibility clock owns drawing and outgoing-slot disposal; Back reverses its current value. Same-chat payload updates preserve the clock's progress. Key child content and retained origins to the transition owner so account/runtime replacement retires the old body. Keep chat pixels live throughout both directions.

## Popups and terminal actions

Use `PopupSurfaceMotion` through the shared alert or keyboard-safe popup boundary. It owns growth, visibility, input retirement and completion. Menus and alert dialogs grow in place and take taps once half grown; a measured morph and other surfaces keep input closed until they settle. Only the first accepted terminal action runs. A dropdown menu stays composed through its exit, so its row uses `closeNow { ... }` and acts on the tap while the menu animates out. After a row tap the exiting menu gives up focus, keys, Back, edge-gesture exclusion and touch at once, so a tap on the screen under its fade lands there. A dialog's caller removes the dialog in the same callback that acts, so dialogs use `close { ... }`, which runs the action after exit completes; a replacement presentation cancels it.

Submission that can fail and leave a dialog open remains with the business owner. Busy dismissals must be rejected before starting exit. Bind destructive or consent callbacks to the exact owner and request accepted by the button; capture its selection before exit starts.

Preserve nonfocusable popup windows and IME ownership. The shared surface clock also controls native window animation.

## Safety and verification

Use `AppMotion` timing and easing tokens. Reduced motion settles without decorative delay. During page movement, reject touches that would land on displaced controls; exiting surfaces must not expose stale accessibility actions.

Exclude chat-list and transcript pixels from reverse page pictures. Live screenshot protection clears retained pictures in every enclosing morph owner. A missing safe reverse frame settles the parent directly.

Keep scroll and header geometry with the retained route owner, above child-route early returns. Verify real entry and Back, interruption, replacement, reduced motion, busy dismissal, large text and RTL. Inspect first, middle and settled frames; a test pass alone does not establish absence of device flicker.
