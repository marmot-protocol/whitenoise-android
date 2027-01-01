package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.mainSourceFile
import dev.ipf.whitenoise.android.motionOwnerSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ComposeHotPathCoverageTest {
    /** Reply preview projection and mention resolution stay remembered and avoid unguarded profile reads. */
    @Test fun composerReplyProjectionAndMentionResolverAreRemembered() {
        val source = source("conversation/composer/ComposerBar.kt").motionOwnerSource()
        val replyMarker = "if (replyingTo != null) {"
        val replyStart = source.indexOf(replyMarker)
        require(replyStart >= 0) { "Reply branch marker missing" }
        val replyBodyStart = replyStart + replyMarker.length
        val mentionPickerMarker = "ComposerSuggestions("
        val mentionPickerStart = source.indexOf(mentionPickerMarker, replyBodyStart)
        require(mentionPickerStart >= 0) { "Mention picker marker missing" }
        val replyBlock = source.substring(replyBodyStart, mentionPickerStart)
        assertTrue(
            "reply mention resolver must be stable until profile presentation changes",
            Regex(
                """remember\(appState,\s*profileRevision\)\s*\{.*?state\.mentionDisplayName\(bech32\).*?}""",
                RegexOption.DOT_MATCHES_ALL,
            ).containsMatchIn(replyBlock),
        )
        assertTrue(
            "reply body projection must be cached by the reply and localized message copy",
            Regex(
                """remember\(replyingTo,\s*messageTextCopy\)\s*\{\s*MessageProjector\.displayBody\(replyingTo,\s*messageTextCopy\)""",
            ).containsMatchIn(replyBlock),
        )
        assertFalse(
            "ReplyPreviewCard must not receive a fresh mention resolver lambda",
            "mentionDisplayName = appState?.let" in source,
        )
        assertFalse(
            "the composer must not subscribe to profile revisions without a reply preview",
            "profileRevisionForCompose" in source.substring(0, replyStart),
        )
    }

    /** Styling and dictation snapshot the live field in the editor and the click handler, respectively. */
    @Test fun composerTextReadsStayInsideEditorOrDictationGesture() {
        val composer = source("conversation/composer/ComposerBar.kt").readText()
        val recovery = source("conversation/composer/ConversationDictationComposerRecovery.kt").readText()
        val editor =
            source("conversation/composer/ComposerDraftContent.kt").readText().functionBody("ComposerDraftEditor")
        assertTrue(
            "the editor, rather than BoxWithConstraints or toolbar content, reads the complete field",
            "ComposerDraftEditor(textState," in composer &&
                "val field = textState.valueState.value" in editor &&
                "rememberComposerEmoji(field.text," in editor,
        )
        assertFalse(
            "the bar must not read the complete field before creating the editor",
            "val text = textFieldValue.text" in composer || "val textFieldValue by textState.valueState" in composer,
        )
        assertTrue(
            "the dictation callback receives a live field reader",
            "draft = { textState.valueState.value }" in composer,
        )
        val action = recovery.functionBody("rememberComposerDictationAction")
        val click = action.indexOf("return {")
        assertTrue("dictation reads the field only after a tap", click >= 0 && action.indexOf("draft()") > click)
    }

    /** Keep live viewport observations in the action and motion scopes that need them. */
    @Test fun chatDragAndPlacementSamplesStayInTheirOwners() {
        val chats = source("chats/ChatsScreen.kt").readText()
        val headMotion = source("chats/ChatListHeadReorderMotion.kt").readText()
        val placement = source("chats/ChatListRowMotionDuration.kt").readText()
        assertTrue(
            "the screen forwards the viewport clock without reading it",
            "val viewportGeneration = { gestureGeneration.longValue + programmaticViewportGeneration }" in chats,
        )
        assertTrue(
            "anchor validation samples the live clock",
            "demotion.viewportGeneration == viewportGeneration()" in headMotion,
        )
        assertTrue(
            "a new target samples the placement predicate without observing subsequent scroll changes",
            "Snapshot.withoutReadObservation(headPromotionEligible)" in placement,
        )
    }

    @Test fun emojiSearchRunsOutsideCompositionAndOffTheMainThread() {
        val source = source("conversation/composer/EmojiPickerContent.kt").motionOwnerSource()
        assertTrue("emoji search must be produced asynchronously", "LaunchedEffect(query, entries)" in source)
        assertTrue(
            "emoji filtering must run on the Default dispatcher",
            "withContext(Dispatchers.Default) { emojiSearchSections(EmojiData.search(entries, query)) }" in source,
        )
        assertFalse(
            "emoji filtering must not run synchronously from remember during composition",
            Regex("""remember\([^)]*\)\s*\{\s*(emojiSearchSections\()?EmojiData\.search""").containsMatchIn(source),
        )
        assertTrue(
            "results from a superseded query must not present an empty state",
            "model.searchedQuery == query" in source,
        )
    }

    /** Playback ticks stay row-scoped, while native confirmation preserves the optimistic row identity. */
    @Test fun conversationScreenDoesNotSubscribeToTtsPlaybackState() {
        val screenSource = source("conversation/ConversationScreen.kt").motionOwnerSource()
        val timelineRowSource = source("conversation/TimelineRow.kt").motionOwnerSource()
        val timelineRowTtsSource = source("conversation/TimelineRowTtsHighlight.kt").motionOwnerSource()
        assertFalse(
            "ConversationScreen must not collect TTS playback state",
            Regex("""ttsController\.state\s*\.?\s*collectAsState(WithLifecycle)?\s*\(""")
                .containsMatchIn(screenSource),
        )
        assertTrue(
            "TimelineRow must delegate bubble rendering to a row-scoped restart scope",
            "TimelineRowMessageBubble(" in timelineRowSource,
        )
        val bubbleScopeKey =
            "key(controller.boundAccountRef, controller.group.groupIdHex, item.presentationId)"
        assertTrue(
            "TimelineRow must key the restart scope by account, group and stable presentation identity",
            bubbleScopeKey in timelineRowSource,
        )
        assertTrue(
            "Row-scoped TTS highlight projection must filter by message id",
            "timelineRowTtsHighlightPassage(" in timelineRowTtsSource,
        )
        assertTrue(
            "Row-scoped TTS subscription must filter playback updates per message",
            "produceState" in timelineRowTtsSource &&
                "distinctUntilChanged()" in timelineRowTtsSource,
        )
    }

    /** Cache revisions reach the selection and kept-card owners outside the screen scope. */
    @Test fun conversationPassesMediaCacheStateToScopedOwners() {
        val conversation =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationScreen.kt")
                .functionBody("ConversationScreen")
        val composerVisibility =
            source("conversation/ConversationComposerPresentation.kt")
                .readText()
                .substringAfter("fun ConversationSurfaceState.hasVisibleComposer(", "")
                .substringBefore("\n/**")
        assertFalse(
            "ConversationScreen must only pass the cache state through",
            Regex("""\bmediaCacheRevision\s+by\b|\bmediaCacheRevisionState\s*\.\s*value\b""")
                .containsMatchIn(conversation),
        )
        assertTrue(
            "The shell's composer visibility must follow the same derived selection flag as the screen",
            "presentationState.hasSelectedMessages" in conversation &&
                "!hasSelectedMessages" in composerVisibility &&
                "selectedMessages" !in composerVisibility,
        )
        val transcript = source("conversation/ConversationTranscriptContent.kt").readText()
        assertTrue(
            "kept thumbnails must observe the cache in their own overlay",
            "ConversationKeptMessagesOverlay(" in transcript && "mediaCacheRevisionState.value" !in transcript,
        )
        assertTrue(
            "batch selection must refresh cache eligibility outside composition",
            "ConversationSelectionEffect(" in conversation &&
                "observeBatchSelectionCache(" in source("conversation/ConversationSelectionEffect.kt").readText(),
        )
        val messageList = source("conversation/ConversationMessageList.kt").readText()
        assertTrue(
            "lazy row reuse must use the bubble shape",
            "rememberTimelineContentTypes(controller)" in messageList &&
                "contentType = { _, item -> timelineContentTypes.typeOf(item) }" in messageList,
        )
    }

    /** An arriving message recomposes the new row and its neighbour, not every visible row (#4944). */
    @Test
    fun transcriptRowsSkipWhenOnlyOtherRowsChange() {
        val inputs = source("conversation/ConversationTranscriptInputs.kt").readText()
        val rowInputs = inputs.substringAfter("data class ConversationTimelineRowInputs(").substringBefore("\n)")
        assertFalse(
            "the shared row holder must not carry the timeline or a whole-timeline map; each changes on every arrival",
            Regex("""val \w+: (List<TimelineMessage>|Map<String,\s*BatchMessageSelection>)""")
                .containsMatchIn(rowInputs),
        )
        val item = source("conversation/ConversationTimelineItem.kt").readText()
        val signature = item.substringAfter("internal fun ConversationTimelineItem(").substringBefore(") {")
        assertTrue(
            "a row must be restartable and take its neighbours, not its index",
            "@NonRestartableComposable" !in item && "index" !in signature && "older: TimelineMessage?" in signature,
        )
    }

    /** An arriving message builds no whole-timeline selection lookup and types only its own row (#4944). */
    @Test
    fun arrivalsBuildSelectionLookupsAndContentTypesOnlyOnDemand() {
        val conversation =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationScreen.kt")
                .functionBody("ConversationScreen")
        assertTrue(
            "selection lookups must come from the lazy index",
            "ConversationTimelineSelectionIndex(renderedTimeline, selectableMessages)" in conversation,
        )
        assertFalse(
            "the screen must not build whole-timeline selection maps on every timeline change",
            Regex("""val (orderedTimelineIds|timelineIdSet|timelineSelectionById|invalidVisibleMessageIds)\b""")
                .containsMatchIn(conversation),
        )
        val contentTypes = source("conversation/ConversationTimelineContentType.kt").readText()
        val remembered =
            contentTypes.substringAfter("fun rememberTimelineContentTypes(").substringBefore("\n}\n")
        assertFalse(
            "content types must not be resolved for the whole timeline when it changes",
            Regex("""\.(associateBy|associate|map)\b""").containsMatchIn(remembered),
        )
    }

    /** Chat-list search reads its rows once per dataset and matches once per query; the body reads no scroll state. */
    @Test fun chatListScrollAndRowSearchWorkAreIsolatedFromScreenComposition() {
        val source = source("chats/ChatsScreen.kt").motionOwnerSource()
        val compact = source.replace(Regex("\\s+"), "").replace(",)", ")")
        val indexKeys = "appState,accountRef,generation,scopedSourceList,groupTitleCopy,messageCopy,profileRev"
        val indexOnce = "remember($indexKeys){valtitles=AccountChatTitles("
        val matchOnce = "remember(index,normalizedSearchQuery,effectiveFolderChatIds,messageSearchConstraints){"
        assertTrue(
            "scroll index must be observed from snapshotFlow",
            "snapshotFlow { chatListState.firstVisibleItemIndex }" in source,
        )
        assertFalse(
            "ChatsScreen must not subscribe to the scroll index through derivedStateOf",
            "derivedStateOf { chatListState.firstVisibleItemIndex }" in source,
        )
        assertTrue(
            "the normalized search needle must be remembered once per query",
            "val normalizedSearchQuery = remember(trimmedQuery) { localeInvariantFold(trimmedQuery) }" in source,
        )
        assertTrue(
            "titles and previews must be read once per result dataset, and matched once per query",
            indexOnce in compact && matchOnce in compact && "projectChatListSearchSections(" in source,
        )
    }

    /** The draft is restored through the helper that does not observe DraftStore. */
    @Test fun conversationDraftIsRestoredWithoutObservingTheStore() {
        val draftHelper =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ComposerDraftRestoreLogic.kt")
                .functionBody("rememberConversationDraft")
        assertTrue("rememberRestoredDraftSnapshot(" in draftHelper)
        assertFalse("appState.draftSnapshotFor(" in draftHelper)
    }

    /** Draft and chat-list scroll reads stay out of ConversationScreen and ChatsScreen bodies. */
    @Test fun conversationDraftAndChatsScrollReadsStayOutOfScreenBodies() {
        val conversationBody =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationScreen.kt")
                .functionBody("ConversationScreen")
        val draftRestoreLogic =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ComposerDraftRestoreLogic.kt")
        val restoredDraftHelper = draftRestoreLogic.functionBody("rememberRestoredDraftSnapshot")
        val entryRevisionHelper = draftRestoreLogic.functionBody("rememberUserTextEditRevisionOnEntry")
        assertFalse(
            "ConversationScreen must not read DraftStore directly during composition",
            "appState.draftSnapshotFor(" in conversationBody,
        )
        assertTrue(
            "ConversationScreen must read restored drafts through rememberConversationDraft",
            "rememberConversationDraft(" in conversationBody,
        )
        assertTrue(
            "ConversationScreen must capture entry edit revision without observation",
            "rememberUserTextEditRevisionOnEntry(" in conversationBody,
        )
        assertTrue(
            "Restored draft snapshot helper must avoid snapshot observation on DraftStore",
            "Snapshot.withoutReadObservation" in restoredDraftHelper,
        )
        assertTrue(
            "Entry edit revision helper must avoid snapshot observation on the composer text state",
            "Snapshot.withoutReadObservation" in entryRevisionHelper,
        )
        val chatsBody =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/chats/ChatsScreen.kt")
                .functionBody("ChatsScreen")
        val anchorCallStart = chatsBody.indexOf("rememberSearchBodyAnchorRestoration(")
        assertTrue("ChatsScreen must call rememberSearchBodyAnchorRestoration", anchorCallStart >= 0)
        val anchorCall =
            chatsBody.kotlinBlockFrom(
                openDelimiter = chatsBody.indexOf('(', anchorCallStart),
                description = "rememberSearchBodyAnchorRestoration call",
                opening = '(',
                closing = ')',
            )
        assertTrue(
            "ChatsScreen must pass listState = chatListState to rememberSearchBodyAnchorRestoration",
            Regex("""listState\s*=\s*chatListState\b""").containsMatchIn(anchorCall),
        )
        val atTopStart = chatsBody.indexOf("atTop = {")
        require(atTopStart >= 0) { "Missing atTop callback in ChatsScreen" }
        val atTopCallback =
            chatsBody.kotlinBlockFrom(chatsBody.indexOf('{', atTopStart), "ChatsScreen unread-pull atTop callback")
        assertFalse(
            "ChatsScreen must not read chatListState.firstVisibleItemScrollOffset outside callbacks",
            "chatListState.firstVisibleItemScrollOffset" in chatsBody.replace(atTopCallback, ""),
        )
        val anchorRestorationBody =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/chats/GlobalSearchAnchorRestoration.kt")
                .functionBody("rememberSearchBodyAnchorRestoration")
        assertTrue(
            "rememberSearchBodyAnchorRestoration must snapshot LazyListState without observation",
            "Snapshot.withoutReadObservation" in anchorRestorationBody,
        )
    }

    @Test fun imeAndHeaderOverlapReadsCollapseThroughDerivedStateOf() {
        val appBody =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/WhiteNoiseApp.kt")
                .functionBody("WhiteNoiseApp")
        val imeSource = source("WhiteNoiseAppDictationIme.kt").readText()
        val imeHelper = imeSource.functionBody("rememberDictationImeVisible")
        val providerLaunch = imeSource.functionBody("dictationProviderActivityLaunchEffect")
        assertFalse(
            "WhiteNoiseApp must not read WindowInsets.ime.getBottom directly in its root body",
            "WindowInsets.ime.getBottom(" in appBody,
        )
        assertTrue(
            "Only the provider launch scope should observe the derived IME visibility",
            "rememberDictationImeVisible()" !in appBody &&
                "dictationProviderActivityLaunchEffect(" in appBody &&
                "rememberDictationImeVisible()" in providerLaunch &&
                "derivedStateOf" in imeHelper,
        )
        val folderPillsBody =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/chats/ChatFolderPills.kt")
                .functionBody("ChatFolderPills")
        val profileActionBody =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/profile/PersonProfileContent.kt")
                .functionBody("PersonProfileBottomAction")
        assertTrue(
            "ChatFolderPills must collapse overlappedFraction threshold reads with derivedStateOf",
            Regex("""derivedStateOf\s*\{[^}]*overlappedFraction""").containsMatchIn(folderPillsBody),
        )
        assertTrue(
            "PersonProfileBottomAction must collapse overlappedFraction threshold reads with derivedStateOf",
            Regex("""derivedStateOf\s*\{[^}]*overlappedFraction""").containsMatchIn(profileActionBody),
        )
    }

    /** The message-menu keyboard hand-back reaches ConversationScreen as a reader that only layout calls. */
    @Test fun menuImeHandBackIsReadInLayoutNotConversationComposition() {
        val conversation = "src/main/java/dev/ipf/whitenoise/android/ui/conversation"
        val readers =
            listOf(
                "$conversation/MenuImeBackdrop.kt" to "animatedMenuImeBackdrop",
                "$conversation/ConversationMenuImeHandoff.kt" to "conversationMenuImeBackdrop",
            )
        for ((path, function) in readers) {
            assertTrue(
                "$function must return a reader: returning the animated value recomposes its caller per frame",
                Regex("""^\s*:\s*\(\(\)\s*->\s*Int\)\?\s*\{""").containsMatchIn(
                    appModuleSource(path).afterParameters(function),
                ),
            )
        }
        val conversationBody = appModuleSource("$conversation/ConversationScreen.kt").functionBody("ConversationScreen")
        assertTrue(
            "ConversationScreen must pad the transcript through heldImeBottomPadding",
            "heldImeBottomPadding(presentedImeBottom)" in conversationBody,
        )
    }

    /** Opening or closing the message menu restarts the keyboard effects without recomposing ConversationScreen. */
    @Test fun menuOpenStateIsReadOutsideTheConversationRootScope() {
        val conversation = "src/main/java/dev/ipf/whitenoise/android/ui/conversation"
        // A value-returning composable has no restart scope, so its composition reads recompose its caller.
        val backdrop =
            appModuleSource("$conversation/ConversationMenuImeHandoff.kt").functionBody("conversationMenuImeBackdrop")
        assertFalse(
            "conversationMenuImeBackdrop must key menu effects in MenuImeRestoreEffects",
            Regex("""LaunchedEffect\([^)]*openActionMenuId""").containsMatchIn(backdrop),
        )
        assertFalse(
            "conversationMenuImeBackdrop must not read the open menu during composition",
            "openActionMenuIdState.value" in backdrop,
        )
    }

    /** Mention names convert through a memo, read one account's revision and defer fetches. */
    @Test fun mentionResolutionStaysOffTheCompositionHotPath() {
        val state = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppProfileReaders.kt")
        val mention = state.functionBody("mentionDisplayName")
        assertTrue(
            "mention names must subscribe to the referenced account only",
            "profileAccountRevisionForCompose(" in mention,
        )
        assertTrue(
            "mention names must not subscribe to the global profile revision",
            "Snapshot.withoutReadObservation" in mention,
        )
        assertFalse("mention misses must not start a fetch inline", "requestProfile(" in mention)
        assertTrue(
            "bech32 to hex must go through the cache-only bounded lookup",
            "nostrEntityAccountIds.lookup(" in state,
        )
        assertFalse("profile display readers must never block via runBlocking", "runBlocking" in state)
    }

    /** Returns the source text that follows the parameter list of [function]. */
    private fun String.afterParameters(function: String): String {
        val start =
            Regex("""\bfun\s+${Regex.escape(function)}\s*\(""").find(this)?.range?.last
                ?: error("Missing function $function")
        val parameters = kotlinBlockFrom(start, "parameters for $function", opening = '(', closing = ')')
        return substring(start + parameters.length)
    }

    /** Per-frame placement callbacks store coordinates only; bounds are computed when a gesture needs them. */
    @Test fun scrollPlacementCallbacksDoNotComputeOrWriteGeometryState() {
        fun File.flat() = motionOwnerSource().replace(Regex("""\s+"""), " ")
        val chatRow = source("chats/ChatRow.kt").flat()
        val control = source("common/MeasuredControlClick.kt").flat()
        val swipe = source("conversation/messages/MessageReplySwipe.kt").flat()
        val bubble = source("conversation/messages/MessageBubble.kt").flat()
        val focusSource = source("conversation/messages/FocusedMessageSource.kt").flat()
        val demo = source("settings/LearnMessageDemo.kt").flat()
        val settingsRoute = source("settings/SettingsPageMorphRegistration.kt").flat()
        // Each callback body must be exactly one coordinate assignment, so any bounds read added to it fails here.
        val placementOnlyCallbacks =
            mapOf(
                "ChatRow open-motion origin" to (chatRow to ".onPlaced { activatingCoordinates[0] = it },"),
                "ChatRow drag-selection row" to
                    (chatRow to "}.onPlaced { rowCoordinates[0] = it } } else {"),
                "measured control" to (control to "Modifier.onGloballyPositioned { coordinates[0] = it } to {"),
                "settings route row" to
                    (settingsRoute to "return Modifier.onGloballyPositioned { coordinates[0] = it } to {"),
                "reply-swipe row" to
                    (
                        swipe to
                            "fun Modifier.swipeRow(state: MessageReplySwipeState) = " +
                            "onPlaced { state.rowCoordinates = it } "
                    ),
                "reply-swipe bubble" to
                    (
                        swipe to
                            "fun Modifier.swipeBubble(state: MessageReplySwipeState) = " +
                            "onPlaced { state.bubbleCoordinates = it } "
                    ),
                "message action anchor" to
                    (focusSource to "val anchor = Modifier.onPlaced { press.messageCoordinates[0] = it } if"),
            )
        placementOnlyCallbacks.forEach { (site, contract) ->
            val (text, callback) = contract
            assertTrue("$site placement must only store its coordinates", callback in text)
        }
        listOf(bubble to "replySwipe", demo to "swipe").forEach { (caller, state) ->
            assertTrue("reply swipe must record placement through swipeRow", ".swipeRow($state)" in caller)
            assertTrue("reply swipe must record placement through swipeBubble", ".swipeBubble($state)" in caller)
        }
        assertFalse("the Learn demo must not add its own placement callback", "onGloballyPositioned" in demo)
        assertFalse(
            "reply-swipe bounds must not be snapshot state",
            Regex("""var (row|bubble)BoundsInRoot by mutableStateOf""").containsMatchIn(swipe),
        )
        assertTrue(
            "reply-swipe bounds must be sampled when the drag leaves rest",
            "if (atRest && next > 0f) sampleBoundsAtRest()" in swipe,
        )
        assertTrue(
            "the bubble placement must sit outside the swipe offset so a sample never includes the drag",
            ".swipeBubble(replySwipe) .absoluteOffset {" in bubble,
        )
    }

    /** A Settings page draw and route start only peek their scroll-driven capture inputs: scrolls never re-record. */
    @Test fun settingsPageCaptureInputsArePeekedWithoutObservation() {
        val page = source("settings/SettingsPageMorph.kt").readText()
        val capture = source("settings/SettingsPageMorphCapture.kt").readText()
        listOf("draw", "begin").forEach { name ->
            val body = page.functionBody(name)
            assertTrue("$name must read capture inputs through peekCaptureInputs", "peekCaptureInputs()" in body)
            assertFalse("$name must not observe capture inputs", "captureInputs?.invoke()" in body)
        }
        assertTrue(
            "peeking must not subscribe the caller to scroll",
            "Snapshot.withoutReadObservation { captureInputs?.invoke() }" in capture,
        )
    }

    /** Conversation status, transport, edge-fade, swipe and reveal animations stay off composition hot paths. */
    @Test fun conversationMotionAndStatusAnimationsStayOffCompositionHotPaths() {
        val ttsBar = source("conversation/TtsTransportBar.kt").readText()
        val ttsContent = ttsBar.functionBody("TtsTransportBarContent")
        val ttsLeading = ttsBar.functionBody("TtsLeadingControl")
        assertFalse("TtsTransportBarContent must defer progress reads", "by animateFloatAsState" in ttsContent)
        assertTrue(
            "TtsLeadingControl must share one PlaybackStripPlayButton across Speaking and Paused",
            "is TtsState.Speaking, is TtsState.Paused ->" in ttsLeading,
        )
        val playButton = source("conversation/PlaybackStrip.kt").readText().functionBody("PlaybackStripPlayButton")
        assertFalse("PlaybackStripPlayButton must defer corner reads", "by animateDpAsState" in playButton)
        assertTrue("PlaybackStripPlayButton must read corner in Shape.createOutline", "createOutline(" in playButton)
        val edgeFade = source("conversation/TranscriptEdgeFade.kt").readText()
        assertFalse("TranscriptEdgeFade must not recompose via animateDpAsState", "animateDpAsState" in edgeFade)
        assertTrue(
            "TranscriptEdgeFade must drive its Animatable via snapshotFlow",
            "snapshotFlow { listState.transcriptTopFadeActive() }" in edgeFade,
        )
        val swipeGlyph =
            source("conversation/messages/MessageReplySwipe.kt").readText().functionBody("MessageReplySwipeGlyph")
        assertTrue(
            "MessageReplySwipeGlyph must gate mounting with derivedStateOf",
            "derivedStateOf { state.displayedDistance > 0f }" in swipeGlyph,
        )
        assertTrue("MessageReplySwipeGlyph must use graphicsLayer", ".graphicsLayer {" in swipeGlyph)
        assertTrue(
            "MessageReplySwipeGlyph must read progress inside graphicsLayer",
            "val progress = state.progress" in swipeGlyph.substringAfter(".graphicsLayer {"),
        )
        val updateLimit =
            source("conversation/ConversationFloatingCapsuleReveal.kt").readText().functionBody("updateLimit")
        assertTrue(
            "ConversationFloatingCapsuleReveal.updateLimit must avoid subscribing layout to liftPx",
            "Snapshot.withoutReadObservation" in updateLimit,
        )
        val forwardStatus =
            source("conversation/messages/ForwardOperationStatus.kt")
                .readText()
                .functionBody("ForwardOperationStatus")
        assertFalse("ForwardOperationStatus must defer progress reads", "by animateFloatAsState" in forwardStatus)
        val sideDisc =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/translation/MessageTranslationControls.kt")
                .functionBody("MessageSideDisc")
        assertFalse("MessageSideDisc must defer pressAlpha reads", "pressAlpha by" in sideDisc)
        assertTrue("MessageSideDisc must read pressAlpha in drawBehind", "pressAlpha.value" in sideDisc)
    }

    /** Media viewer motion effects, dialog window animations and video seek scrub cleanup stay isolated. */
    @Test fun mediaViewerMotionAndVideoControlsStayOffCompositionHotPaths() {
        val viewerMotion =
            source("conversation/media/MediaViewerMotion.kt").readText().functionBody("MediaViewerMotion")
        assertTrue(
            "MediaViewerMotion must isolate irreversible close effect",
            "LaunchedEffect(closing) {" in viewerMotion,
        )
        assertTrue(
            "MediaViewerMotion must provide travel progress to MediaViewerFrame",
            "LocalMediaViewerTravelProgress provides travelProgress" in viewerMotion,
        )
        val entryFrame =
            source("conversation/media/MediaViewerEntryFrame.kt")
                .readText()
                .functionBody("rememberMediaViewerEntryFrame")
        assertTrue(
            "Dialog window animations must be disabled whenever Compose owns exit motion",
            "ownsExitMotion" in entryFrame,
        )
        val seekSlider = source("conversation/media/VideoViewerControls.kt").readText().functionBody("VideoSeekSlider")
        assertTrue("VideoSeekSlider must clear scrubbing on dispose", "DisposableEffect(player)" in seekSlider)
    }

    /** Collapsed Markdown bubbles bound composed blocks and force Read more whenever blocks are omitted (#5660). */
    @Test fun collapsedMarkdownBodiesComposeBoundedBlocksAndForceReadMore() {
        val bubbleBlocks =
            source("conversation/messages/BubbleContentBlocks.kt").readText().functionBody("BubbleBodyFooterAndRetry")
        assertTrue(
            "BubbleBodyFooterAndRetry must pass collapsedMaxBodyHeight to MarkdownMessageBody while collapsible",
            "collapsedMaxBodyHeight = collapsedMarkdownHeight" in bubbleBlocks,
        )
        assertTrue(
            "BubbleBodyFooterAndRetry must track cut blocks with rememberMarkdownCollapsedCut",
            "rememberMarkdownCollapsedCut(" in bubbleBlocks,
        )
        assertTrue(
            "BubbleBodyFooterAndRetry must forward forceCollapsed to both BubbleCollapsibleFooterLayout branches",
            Regex("""forceCollapsed\s*=\s*markdownBlocksCut""").findAll(bubbleBlocks).count() == 2,
        )
        val renderer = source("MarkdownRenderer.kt").readText()
        val messageBody = renderer.functionBody("MarkdownMessageBody")
        val blockList = renderer.functionBody("MarkdownBlockList")
        val listView = renderer.functionBody("MarkdownListView")
        assertTrue(
            "MarkdownMessageBody must derive a collapse budget from collapsedMaxBodyHeight",
            "rememberMarkdownCollapseBudget(collapsedMaxBodyHeight" in messageBody,
        )
        assertTrue(
            "MarkdownBlockList must compose only the budgeted block window",
            "markdownCollapsedBlockWindow(" in blockList && "0 until window.groupCount" in blockList,
        )
        assertTrue(
            "MarkdownListView must compose only the budgeted list-item window",
            "markdownCollapsedListWindow(" in listView && "0 until window.itemCount" in listView,
        )
        val footer =
            source("conversation/messages/MessageBubbleFooter.kt")
                .readText()
                .functionBody("BubbleCollapsibleFooterLayout")
        assertTrue(
            "BubbleCollapsibleFooterLayout must show Read more when forceCollapsed is set",
            "!forceCollapsed" in footer && "minOf(contentPlaceable.height, maxBodyHeightPx)" in footer,
        )
    }

    /** Resolves a main UI source file relative to `ui/`. */
    private fun source(relativePath: String): File = mainSourceFile("ui/$relativePath")
}
