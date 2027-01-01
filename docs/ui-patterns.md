# UI patterns

Shared rules for Android screen chrome and interaction containers. They come
from the UI unification tracker (#4049) and the interaction decisions under
#4093. Each slice adds its rule here when it lands. For choosing
a component or pattern, see the [illustrated UI guide](android-ui-patterns.md).

## Page top bar and scaffold

Every ordinary page uses `WhiteNoiseTopBar` inside `WhiteNoiseScaffold`
([`ui/common/WhiteNoiseTopBar.kt`](../app/src/main/java/dev/ipf/whitenoise/android/ui/common/WhiteNoiseTopBar.kt),
[`ui/common/WhiteNoiseScaffold.kt`](../app/src/main/java/dev/ipf/whitenoise/android/ui/common/WhiteNoiseScaffold.kt)).
Settings pages use `SettingsScaffold`, which wraps both. Do not build a page
from a raw `Scaffold`, `TopAppBar` or `CenterAlignedTopAppBar`.

The shared bar gives every page the same:

- start-aligned title in `titleLarge`, with an optional `titleContent` for a
  subtitle such as a selection count;
- leading control (see below), disabled with `navigationEnabled = false`
  while the page commits work;
- bar colour: `containerColor` matches the page canvas and the bar tints to
  `surfaceContainer` when content scrolls under it. Scrolling content needs
  `whiteNoiseVerticalScroll` or a `WhiteNoiseLazyColumn` for the tint to follow;
- banner slot directly below the bar (#3312), placed by the scaffold.

A page whose banner slot must sit above other bar content, such as its own
snackbar host, passes `topNoticeSlot = false` and places `TopNoticeSlot()`
itself.

Out of scope for this rule: the chat list top bar and the collapsing group
details header, which have their own designs. Attachment viewers use the
viewer chrome below.

## Attachment viewer chrome

Every attachment viewer uses `AttachmentViewerChrome`
([`ui/conversation/media/AttachmentViewerChrome.kt`](../app/src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/AttachmentViewerChrome.kt)):
the image and video viewer, PDF and HTML documents, the text reader, the
Nostr event reader, video player and linked image, and the photo editor.

- It leads with Close (an X labelled Close), because a viewer returns to the
  message it opened from.
- The title is one line of `titleMedium` in semibold, with an optional
  `labelMedium` second line such as the sender's time and position.
- Direct actions follow the title, then one overflow slot behind the vertical
  ⋮, built on `WhiteNoiseDropdownMenu` as the toolbar-menu rule in #4098 says.
- Colours come from the theme. Readers dock the chrome on `surface`. Over
  edge-to-edge media it is the themed background under a heavy scrim, so the
  media still runs to the screen edges and the chrome pads itself clear of the
  status bar and side cutouts.
- Controls drawn over a viewer's black area use a black or transparent
  container, a thin outline, and white content in every theme (light, dark,
  AMOLED), including while pressed, disabled, or busy. Never take their
  colours from the light or dark colour scheme.
- A viewer adds no row, notice, or button above its content. What is missing or
  can be loaded shows in its own place in the content, as media that is not
  downloaded yet does in a chat.

## Back arrow or X

The leading control says how the user got here.

| Control | Use it for | Examples |
| --- | --- | --- |
| Back arrow, labelled "Back" (`WhiteNoiseTopBarNavigation.Back`) | A page pushed onto the current stack, including a detail page shown as a full-screen dialog | Settings pages, Donate, Share & Connect, the contact picker, selection review, message details, edit history |
| X, labelled "Close" (`WhiteNoiseTopBarNavigation.Close`) | A modal or full-screen flow that returns to where it started when it is cancelled or finished, and viewers opened from a message | Share to, Forward, every attachment viewer (image, video, document, text, Nostr) and the photo editor |

The icon and its accessibility label always match: an arrow is "Back" and an X
is "Close", and Close always closes. Android system Back leaves the screen the
same way, except that it first dismisses a transient state on the screen, such
as a text selection.

## Interaction decisions (#4093)

The designer's proposals on #4094–#4098 are the accepted standard for which
container an interaction uses and how it applies. Each entry names the task,
the Material API, the White Noise component, what applies or dismisses it, and
a captioned screenshot. A surface that departs from these needs a recorded
exception here.

### Single-choice pickers (#4094)

Choose the container by what the person does with the options. In a list,
dialog or page, mutually exclusive values are Material radio rows
(`RadioButton` in a selectable row), never check marks. A value menu, such as
the read-aloud speed or a smart-folder rule value, is the exception: its rows
are dropdown items and the current value carries a trailing check.

| Task | Material API | App component | Apply and dismiss |
| --- | --- | --- | --- |
| Pick from a short, familiar Settings list (Theme, Auto-lock, the default disappearing timer, Read aloud engine and speed) | `AlertDialog` with radio rows | `ChoiceDialog`, `SpeechChoiceDialog`, `DefaultDisappearingTimerDialog` | A tap applies and closes. Cancel or Back before a tap keeps the current value. A Custom row swaps the rows for its editor in the same dialog, never a second dialog. |
| Browse or search a catalog (App language, Read aloud voices, the Settings translation language) | Page with a top app bar and Back | `LanguageScreen`, `WhiteNoiseChoicePage`, `SpeechChoicePage`, `TranslationLanguagePickerPage` | The current choice is selected and in view. A tap applies. App language stays open so the new language shows; the other catalogs return to their opener. A provider with one or two simple alternatives can still use a dialog. |
| Change something for the current chat (disappearing timer, the in-chat translation language) | `ModalBottomSheet` | `WhiteNoiseModalBottomSheet`, `DisappearingMessagesPickerSheet`, `TranslationLanguagePickerSheet` | A tap applies and closes. A shorter timer keeps its in-sheet consequence warning and confirmation. |
| Compare live previews (Font size, App font, Date & time) | `AlertDialog` | `FontSizeDialog`, `DateTimeFormatDialog` | Each change applies at once and the dialog stays open. Done closes. |
| Audition a staged choice (vibration pattern) | `AlertDialog` | `ConversationNotifyDialogs` | Save applies, Cancel discards. |
| A small inline choice beside the setting it qualifies (smart-folder rule values, notification previews) | `DropdownMenu` or inline radios | `FolderChoice` on `WhiteNoiseDropdownMenu` | A tap applies. The current value is checked. |

Multi-select search filters keep their own apply behaviour. Use
`WhiteNoiseSheetChoiceRow` for single-choice rows in a sheet.

Recorded exceptions:

- The Speech (dictation) provider stays a sheet (`DictationProviderSheet`). The
  same chooser opens over the conversation when dictation starts with no
  provider chosen, which is the current-chat case. It also lists the installed
  apps again on return from their setup. Settings › Voice & language › Dictation
  reuses it.
- The notification profile sheet (`NotificationProfileQuickSheet`) is a quick
  action, not a single choice. Its radio rows only pick which profile to turn
  on, and a duration row applies it. Turning the active profile off is the same
  sheet. It opens over the chat list, Settings › Notification profiles and,
  with App Lock on, the Quick Settings tile, so there is no Settings page
  beneath it. Without App Lock the tile shows its own Android alert dialog,
  where a choice applies at once.
- Choosing a profile is a sheet, because it picks who acts rather than a
  setting's value: switching profile from the chat list or Settings
  (`AccountSelectorSheet`, which also offers Add profile), the sending account
  in Share to and Forward (`ShareChatPickerAccountSheet`), and a saved profile on
  Welcome (`RetainedProfilesSheet`). A tap normally switches and closes. A
  profile that needs recovery or was unlinked asks first.
- New group setup opens the chat timer sheet (`DisappearingMessagesPickerSheet`)
  for the group it is creating.
- Adding a smart-folder filter is a sheet over the folder editor
  (`SmartFolderAddFilter`). Choosing a filter type opens its editor, and
  confirming the filter updates the folder's rules. An existing folder saves
  that at once, and a new folder waits for its top-bar Save.

| Screenshot | What to look for |
| --- | --- |
| <img src="../app/src/test/snapshots/choice_dialog_light.png" width="195" alt="Radio choice dialog with Cancel"> | Short list: radio rows, no confirm button, Cancel keeps the value. |
| <img src="../app/src/test/snapshots/language_screen_light.png" width="195" alt="App language page with the selected language"> | Catalog page: Back, and the selected language visible before anything changes. |
| <img src="../app/src/test/snapshots/tts_voice_page_light.png" width="195" alt="Read aloud voice page with radio rows"> | The voice catalog on `SpeechChoicePage`: one radio row per voice, unavailable voices disabled with their reason. |
| <img src="../app/src/test/snapshots/default_disappearing_dialog_light.png" width="195" alt="Default disappearing timer as a radio dialog"> | A Settings default is a dialog, not the chat's sheet. |
| <img src="../app/src/test/snapshots/appearance_date_time_format_dialog_light.png" width="195" alt="Date and time preview with Done"> | Live preview: the change has already applied, so the button is Done. |

### Pages and full-screen dialogs (#4095)

| Task | Material API | App component | Apply and dismiss |
| --- | --- | --- | --- |
| Open a place to read or browse: Message info, edit history, a Settings sub-page | Page with a top app bar and Back (system Back does the same) | `SettingsScaffold` or `WhiteNoiseScaffold` with `WhiteNoiseTopBar` | The toolbar arrow and system Back return to the place that opened it. About → Developer returns to About, Help & support → Developer returns there, and a Settings search result returns to the results. |
| Start a task to finish or abandon: Forward, Share to, create and edit flows with staged changes | Full-screen dialog | `WhiteNoiseTopBar` with `WhiteNoiseTopBarNavigation.Close` | Selecting recipients only prepares the task. The named action (Forward) completes it. Close abandons it and returns to the conversation. |

Attachment viewers are not in this row: they lead with Close, as the viewer
chrome rule above says, because they return to the message they opened from.

Settings sub-pages are destinations in the Settings navigation
(`SettingsDetail` in `ui/navigation/AppDestinations.kt`), never content swapped
in place: Linked devices, Notification profiles, a relay's details, a stored
attachments list, an emoji set's preview and the licenses. Licenses is the
reference: About → Open source licenses → one notice are three pages, each
with Back. Opening a page pushes it above the page that opened it, an item page
carries its item in the route (`ShellRoute.Settings.arg`, such as the notice
or the relay URL), and the opened chain survives process death. A deep link or
notification that opens a page directly gets the page's fixed parents instead.

| Screenshot | What to look for |
| --- | --- |
| <img src="../app/src/test/snapshots/licenses_list_light.png" width="195" alt="Open source licenses page with a Back arrow"> | A page to browse: Back, and rows that lead one level deeper. |
| <img src="../app/src/test/snapshots/forward_message_picker_dark.png" width="195" alt="Forward task with Close and a Forward action"> | A task: Close abandons, Forward submits. |

### Bottom sheets (#4096)

Use a modal bottom sheet for a secondary task whose meaning comes from what is
underneath it: media for the current draft, the current chat's timer. Opening
it keeps the originating draft or chat position, and Back or a swipe dismisses
it where the flow allows. Who reacted to a message is a compact popup instead;
see the item menus below.

| Task | Material API | App component | Apply and dismiss |
| --- | --- | --- | --- |
| Secondary task tied to the screen underneath | `ModalBottomSheet` | `WhiteNoiseModalBottomSheet`, never Material's sheet directly | Back or swipe dismisses. A choice applies as the picker rules above say. |
| Camera scanner | Full-screen dialog | `QrScannerDialog`, with Close | Close and system Back turn the camera off and return to the flow that opened it. A scan result hands back to that flow. |
| A form that grows past one task | Page with Back | `SmartFolderPeopleConditionPage` | If finishing needs sheet → dialog → another picker, the flow is a page instead. The smart-folder People filter is one page with its people list inline; Back after a change asks before discarding. |
| Ongoing progress the person can leave | Inline status | — | Show it inline where the person can safely continue elsewhere. |

Recorded exception: Sign out and Sign out & wipe stay sheets
(`AccountWipeAndSignOut.kt`). Sign-out carries a key-package choice and wipe
needs room to explain what disappears. Their confirmation steps stay as they
are. A simple destructive decision anywhere else is a confirmation dialog.

| Screenshot | What to look for |
| --- | --- |
| <img src="../app/src/test/snapshots/disappearing_messages_sheet_confirm_dark_green.png" width="195" alt="Confirmation before applying a shorter timer"> | The chat timer: a shorter timer confirms inside the sheet. |
| <img src="../app/src/test/snapshots/profile_keys_wipe_sheet_light.png" width="195" alt="Sign out and wipe sheet"> | The recorded exception: the wipe sheet explains exactly what is destroyed. |
| <img src="../app/src/test/snapshots/qr_scanner_idle_dark.png" width="195" alt="QR scanner as a full-screen task with Close"> | The camera scanner is a full-screen task with Close, not a sheet with a handle. |

### Confirmation, Undo and the error colour (#4097)

Ask what the person would lose, and whether White Noise can put it back.

| Task | Material API | App component | Apply and dismiss |
| --- | --- | --- | --- |
| Irreversible loss (delete, clear a log, remove an emoji set, remove an account, wipe) | `AlertDialog` | `ConfirmDialog(destructive = true)` | Name what is affected and the action. The confirm button is in the error colour and Cancel is neutral and safe. |
| Delete a message | `AlertDialog` | `MessageDeleteDialog` | When both scopes exist, offer Delete for me, Delete for everyone and Cancel. Choosing a scope carries it out. |
| A reversible change that White Noise can restore | `Snackbar` with an Undo action, or inline Undo in a staged edit | `WhiteNoiseSnackbarHost`, the relay editor's Undo | The change runs at once. Undo restores the prior state. Downloading something again, or losing a discarded draft, is not Undo, so those confirm instead. |
| Leave an editor | — | Folder editor, photo editor | An unchanged editor just closes. Real edits ask with a named, error-coloured Discard. |

Every destructive command is in the error colour wherever it appears, in a
dialog or a menu row (`WhiteNoiseMenuItem(destructive = true)`): folder Discard,
Replace rules, photo editor Discard, account removal, Delete for me, and
groups-in-common Remove. Diagnostics › Clear and removing an emoji set confirm
first.

| Screenshot | What to look for |
| --- | --- |
| <img src="../app/src/test/snapshots/message_delete_dialog_both_light.png" width="195" alt="Delete message dialog with both scopes"> | The scope is named before acting, and Cancel keeps the message. |
| <img src="../app/src/test/snapshots/diagnostics_clear_confirm_light.png" width="195" alt="Clear diagnostic events confirmation"> | Clearing the log says the entries will be lost. Clear is error-coloured. |
| <img src="../app/src/test/snapshots/account_setup_relay_editor_undo_amoled.png" width="195" alt="Relay editor with inline Undo"> | A real reversible change: the removed relay can be restored before Review changes. |

### Item menus and toolbar menus (#4098)

| Task | Material API | App component | Apply and dismiss |
| --- | --- | --- | --- |
| Hold a message | Custom overlay | `FocusedMessageActions` | Recorded exception: the held message, its reaction rail and its actions stay together, so the content being acted on stays visible. |
| Tap a reaction pill | `Popup` anchored to the reactions | `ReactionDetailsSheet` | Recorded exception: who reacted opens as a compact card in the long-press menu's container, below the tapped reactions or above them when there is no room, so it never covers the composer. Outside tap or Back dismisses; the keyboard stays open. |
| Hold a chat row or a search result | `DropdownMenuPopup`, anchored at the touch point | `WhiteNoiseAnchoredMenu` | One touch-anchored item menu near the press, inside the visible window. Its actions affect only that row or result. Chat rows and recent search results share it. |
| Tap a toolbar or row button | `DropdownMenu` anchored to its button | `WhiteNoiseDropdownMenu` with `WhiteNoiseMenuItem` | Miscellaneous screen actions sit behind the vertical ⋮. A specific action such as Share keeps its own icon when every option is a way to share. Within one menu, every row has an icon or none does. A value menu marks the current value (`selected`), as the read-aloud speed menu does. Destructive rows use the error colour. |

Feature code never calls `AnimatedDropdownMenu` or Material's `DropdownMenu`
directly. `UiBypassRatchetTest` counts the remaining callers and only lets the
count fall. `WhiteNoiseAnchoredMenu` stays as the item menu, so #4058 does not
retire it.

| Screenshot | What to look for |
| --- | --- |
| <img src="../app/src/test/snapshots/focused_overlay_keyboard_open_light.png" width="195" alt="Message long-press overlay"> | The documented exception for messages. |
| <img src="../app/src/test/snapshots/chat_context_menu_light.png" width="195" alt="Item menu anchored to a chat row"> | The shared item menu: commands for the held chat only. |
| <img src="../app/src/test/snapshots/tts_transport_rate_popup_light.png" width="195" alt="Read aloud speed menu with the current speed checked"> | A value menu on the shared dropdown: the current speed is checked. |

## Other interaction types

These rows record what the code already does for the audit's remaining
purposes. No designer decision covers them yet, and one would replace its row.
Where the code is split, the dominant pattern is the standard and the rest are
listed exceptions. Every alert dialog is drawn on the shared surface
(`DialogSurfaceCoverageTest` in the [gate registry](invariant-gates.md#registry)).

| Interaction | Standard container and component | Apply and dismiss | Exceptions |
| --- | --- | --- | --- |
| Info: an error, result or notice to acknowledge | `WhiteNoiseAlertDialog` with a title and body ([`WhiteNoiseDialogs.kt`](../app/src/main/java/dev/ipf/whitenoise/android/ui/common/WhiteNoiseDialogs.kt)) | One acknowledgement closes it, usually OK. A recovery action such as Retry, Copy or Share sits beside Close or Cancel. Progress (the app update, share import, leaving chats in bulk) is the same dialog, with Cancel only where the work can stop. | Information that qualifies a setting is inline beside it: a callout (`WhiteNoiseCallout`) or a Details disclosure (`DiagnosticsChoiceDetails`). An explanation that needs room is a sheet: `LongPressExplanation.kt`, AI agent setup and forwarding progress. Signing out shows a loading indicator over the whole window that blocks Back (`SignOutProgressDialog`). The wipe progress and outcome sheets belong to the Sign out & wipe exception. |
| Form or text entry: one or two values | `WhiteNoiseAlertDialog` with `WhiteNoiseTextField` (rename a device, name an emoji, the Settings custom speech rate) or `WhiteNoiseSecureTextField` (the export password) | A named confirm saves. Cancel discards. | Staged create and edit flows follow #4095: a page or a full-screen task with Close (new chat, Add profile, media preview). A new folder and a notification profile save from the top bar, group and profile edit from a bottom action bar, and an existing folder saves as it is edited. Add relay, Configure quick reactions and Report message are sheets. Create poll is one dialog with its question, options and deadline (`PollCreateDialog`). The read-aloud speed menu edits a custom rate inside the menu. Nickname & notes draws its own secure dialog frame (`ContactPrivateDetailsFrame`), and picture crop is a full-screen dialog (`IdentityImageCropDialog`). |
| Confirm a step that loses nothing (consent, start, review) | `ConfirmDialog` with `destructive = false` ([`ConfirmDialog.kt`](../app/src/main/java/dev/ipf/whitenoise/android/ui/common/ConfirmDialog.kt)), or `WhiteNoiseAlertDialog` with the same parts | A title, what will happen, a named confirm and a neutral Cancel. Cancel changes nothing. | Device-link consent, including an incoming link request, and the compromise alert fill the screen (`DeviceLinkConsentDialog`, `CompromiseAlert`). The audit upload consent puts custom content on the shared dialog surface (`AuditUploadConsentDialog`). Biometric and Quick Settings tile prompts belong to the platform. |
| Pick several from a short list | `WhiteNoiseAlertDialog` with switch rows (`WhiteNoiseDialogToggleRow`, auto-download networks) or checkbox rows (`WhiteNoiseDialogCheckRow`, search filters) | Each toggle applies at once. Done closes. | When the choice feeds one write, the dialog stages it and a named action applies it: Add to folder (Save), Choose audit files (Export). The startup usage-diagnostics prompt is a sheet with no confirm button (`UsageDiagnosticsPrompt`): each choice saves when toggled, and closing it by any means records a decline for any choice still pending. If that save fails, the sheet can still close with the choice unsaved. Chat header shortcuts is a Settings page of toggles. Choosing recipients is a full-screen task (Forward, Share to). |
| Pick people or chats | `WhiteNoiseEntityPickerSheet` ([`WhiteNoiseEntityPickerSheet.kt`](../app/src/main/java/dev/ipf/whitenoise/android/ui/common/WhiteNoiseEntityPickerSheet.kt)), opened from an editor or a decision: folder and notification-profile members, the search chat and sender filters, transfer admin when leaving chats in bulk | Rows are searchable. With `multiple`, a row toggles its checkbox and Done closes. Otherwise a tap selects and closes. A pick that changes roles then asks with a `ConfirmDialog`. | A picker that is the whole task is a page (contact picker, new group recipients, Add to groups, Make admin) or a full-screen task (Forward, Share to). The smart-folder People filter is a page (#4096). Transfer admin in group details builds the same sheet by hand (`TransferAdminSheet`), and its pick also confirms first. One shared component is #4049's work. |
| Onboarding step | A page on `WhiteNoiseScaffold` with `WhiteNoiseTopBar`. Find people keeps its actions with the contact field. Sign in and account setup use `OnboardingPinnedActionPage` to keep its actions below the scrolling content. | Edits stay staged on the page until its named action submits them. On Sign in, the key waits for Sign in, and Back returns to the opener when nothing is running. | Welcome builds its own `Scaffold` so that first run has no bar (counted by `UiBypassRatchetTest`). Add profile, and the remote signer's Pair again, reuse these pages in a full-screen dialog. Link this device is a full-screen dialog (`DeviceLinkOffer.kt`). |
| Navigation hub | A `SettingsScaffold` page of `SettingsGroup` rows | A `SettingsLink` row opens its `SettingsDetail` destination (#4095). A value row shows the current value and opens that value's choice container. A switch applies at once. | — |

The audit's other purposes have sections above: single choice (#4094), detail
pages and lists (#4095), destructive confirmation (#4097), action menus (#4098)
and viewers (attachment viewer chrome). Actions on several selected items use a
selection bar in place of the top bar (`ChatListSelectionBar`,
`MessageSelectionBar`), or in place of the filter chips in shared media
(`SharedPhotoSelectionBar`). Members keeps its page top bar, with the count as
its title and Close as its navigation, and pins Remove below the list as the
chat list does (`GroupMemberSelectionBar`). Media, emoji, GIF and sticker pickers
are sheets over the draft or field they fill (#4096), and Gallery opens the
system photo picker. Gallery and Files (the system document picker) stage
attachments for Send. Contact opens the system contact picker, then a preview
where the person chooses which fields to share and taps Send. Tapping a GIF or a
sticker sends it, and a sticker's sheet closes once the send succeeds. Emoji go
into the field. The composer's emoji pane and @mention suggestions are inline,
and dates and times use the shared date and time picker dialogs. The location
picker is a full-screen task that sends with its own button.

Feature code builds dialogs on `WhiteNoiseAlertDialog`, `ConfirmDialog` or
`PlaybackDialog`. A dialog with a custom body puts it on `WhiteNoiseDialogSurface`
inside `AnimatedBasicAlertDialog`, as in `AuditUploadConsentDialog`. The
`DIALOG` rule in `UiBypassRatchetTest` counts the
remaining raw `Dialog(` calls and lets the count only fall. They are the
full-window exceptions named above (device-link steps, consent and devices,
the compromise alert, picture crop, Nickname & notes, signing out, Pair again)
and two viewers: the GIF and Nostr image
viewers.

## Elevation

Every shadow and tonal elevation comes from a `WhiteNoiseElevation` token
([`ui/theme/WhiteNoiseElevation.kt`](../app/src/main/java/dev/ipf/whitenoise/android/ui/theme/WhiteNoiseElevation.kt)),
on Material 3's six levels, or from a Material component default such as the
menu and alert dialog elevations. Name the kind of surface, never a number.

| Token | Level | Drawn as | Use it for |
| --- | --- | --- | --- |
| `None` | 0 dp | — | A surface that lies on its parent |
| `Docked` | 3 dp | Tint | Bottom bars, panels and docked action rows |
| `Menu` | 3 dp | Shadow | Menus and popups |
| `ProfileAvatar` | 3 dp | Shadow | The profile editor's avatar over its banner |
| `FloatingControl` | 6 dp | Shadow | Floating controls and FABs, the same at rest, pressed, focused and hovered (`floatingControlFabElevation()`) |
| `Dialog` | 6 dp | Tint | Dialogs |
| `KeptCard` | 6 dp | Shadow | The message card kept on screen over the transcript |

A surface that floats over moving content casts a shadow. A surface that sits
in the layout takes a tint. Recorded exception: the chat list's new-message pen
is flat, so its morph into the composer casts no shadow.
`ElevationTokenCoverageTest` rejects an elevation literal outside `ui/theme`.

## Press feedback

A round or rounded control draws its press highlight on its visible shape. A
small glyph can keep a larger touch target. Pair `shapedTouchTarget` (the touch
area) with `shapedPressFeedback` (the visible shape), using `CenteredCircleShape`
for a round glyph in a wider slot
([`ui/common/ShapedTouch.kt`](../app/src/main/java/dev/ipf/whitenoise/android/ui/common/ShapedTouch.kt)),
or `FloatingControlDisc` for a floating control. The clip belongs in the
click's own modifier chain. Never put a click modifier inside a shaped
`Surface`'s modifier or before a round clip. Never wrap a round child in a
clickable box unless the child draws the matching `shapedPressFeedback`, and
never stretch an `IconButton` into a capsule.
`indication = null` is allowed only when the control receiving the clicks draws
feedback for the same interaction source. `ShapedTouchFeedbackCoverageTest`
enforces this and counts the audited exceptions.
