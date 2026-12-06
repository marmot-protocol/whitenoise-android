package dev.ipf.whitenoise.android.ui.group

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.motionOwnerSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TtsAutoReadWiringCoverageTest {
    /** Text to speech screen wires global default to app state. */
    @Test
    fun textToSpeechScreenWiresGlobalDefaultToAppState() {
        val body = source("ui/settings/TextToSpeechScreen.kt").functionBody("TextToSpeechScreen")

        assertTrue("global default must read preference state", "ttsAutoReadPrefs" in body)
        assertTrue(
            "global default toggle must persist through AppState",
            "appState.setTtsAutoReadGlobalDefault(it)" in body,
        )
        assertTrue("global default row must be composed", "TTS_AUTO_READ_GLOBAL_DEFAULT_ROW_TAG" in body)
    }

    @Test
    fun groupDetailsScreenWiresPerChatOverridePicker() {
        val body = source("ui/group/GroupDetailsScreen.kt")

        assertTrue("group details must observe auto-read prefs", "ttsAutoReadPrefs" in body)
        assertTrue("group details must resolve per-account override", "overrideFor(accountRef" in body)
        assertTrue("picker must be shown from the action row", "showAutoReadPicker = true" in body)
        assertTrue(
            "picker must delegate to AppState",
            "setConversationAutoReadOverride(controller.group.groupIdHex" in body,
        )
        assertTrue(
            "opening chat settings resolves speech availability once",
            "appState.refreshTtsAvailability(ifNeeded = true)" in body,
        )
        assertTrue(
            "the auto-read setting is shown once discovery confirms a usable engine",
            "if (appState.ttsDiscoveryComplete && appState.ttsCanOfferPlayback)" in body,
        )
    }

    /** The open-time trigger waits for the reveal, reads the bounded backlog and starts through auto-read ownership. */
    @Test
    fun conversationTtsEffectsOpenIdleTriggerUsesRevealedBacklogAndAutoReadOwnership() {
        val body = source("ui/conversation/ConversationTtsEffects.kt")
        val openEffectStart = body.indexOf("LaunchedEffect(controller, chatId, transcriptReadyToReveal)")
        val openEffectEnd = body.indexOf("// The process-owned continuation", openEffectStart)
        val openEffect = body.substring(openEffectStart, openEffectEnd)

        assertTrue(
            "open-time auto-read must wait for the authoritative transcript reveal",
            "if (!transcriptReadyToReveal) return@LaunchedEffect" in openEffect,
        )
        assertTrue(
            "open-time auto-read must use bounded backlog helper",
            "autoReadBacklogEntries()" in openEffect,
        )
        assertTrue(
            "open-time auto-read must use auto-read session ownership",
            "startAutoReadAfterConsent(" in openEffect &&
                "speakAloudAutoRead(" in body.functionBody("startAutoReadAfterConsent"),
        )
        assertFalse(
            "open-time auto-read must not use manual speech entry",
            "appState.speakAloud(" in openEffect,
        )
        val backlogHelper =
            body.substring(
                body.indexOf("suspend fun autoReadBacklogEntries()"),
                body.indexOf("// Auto-read (#1483):"),
            )
        assertTrue(
            "open backlog must respect effective auto-read setting",
            "appState.isConversationAutoRead(controller.group.groupIdHex)" in backlogHelper,
        )
    }

    @Test
    fun processOwnedLiveContinuationUsesNativeWindowsAndRejectsReplacedSessions() {
        val body = source("state/TtsAutoReadContinuation.kt")
        val app = source("state/AppReadAloud.kt")

        assertTrue(
            "both auto-read starts must attach their own native continuation",
            app.split("ttsAutoReadContinuation.start(").size == 3,
        )
        assertTrue(
            "live speech must use the existing native window seam",
            "conversationLiveSubscriptions().openTimeline(" in body,
        )
        assertTrue(
            "the anchor must come from the accepted speech queue",
            ".queuedMessagesSnapshot()" in body.functionBody("start"),
        )
        assertTrue("live speech must retain the exact account owner", "appState.activeAccountRef == account" in body)
        assertTrue("live speech must retain the exact conversation owner", "ownsTtsAutoReadSession(group)" in body)
        assertTrue("replacement playback must invalidate the native consumer", "state.sessionId == run.session" in body)
        assertTrue(
            "only speaking and paused sessions may append",
            "state is TtsState.Speaking || state is TtsState.Paused" in body,
        )
        assertTrue("live speech must consume complete native windows", "active.nextWindow()" in body)
        assertTrue(
            "live speech must append rather than replace",
            "host.controller.appendSpeech(entry, run.locale)" in body,
        )
        assertFalse(
            "the disposed screen must not own a competing live collector",
            "if (!seededLastId)" in source("ui/conversation/ConversationTtsEffects.kt"),
        )
    }

    /** Withheld notification transcripts must gate every automatic speech lane, not only paint. */
    @Test
    fun notificationTranscriptRevealOwnsOpenAndLiveAutoRead() {
        val effects = source("ui/conversation/ConversationTtsEffects.kt").replace(Regex("\\s+"), " ")
        val screen = source("ui/conversation/ConversationScreen.kt").replace(Regex("\\s+"), " ")
        val open = effects.substringAfter("LaunchedEffect(controller, chatId, transcriptReadyToReveal) {")

        assertTrue(
            "the screen must pass the same reveal owner used by paint and accessibility",
            "transcriptReadyToReveal = transcriptReadyToReveal" in screen,
        )
        assertTrue(
            "automatic speech must restart only for a revealed transcript",
            effects
                .split("LaunchedEffect(controller, chatId, transcriptReadyToReveal)")
                .size == 2,
        )
        assertTrue(
            "open and live speech must fail closed before any projection work",
            open.trimStart().startsWith("if (!transcriptReadyToReveal) return@LaunchedEffect"),
        )
        assertTrue(
            "the live lane must run inside the reveal-gated effect, after the backlog attempt",
            open.indexOf("autoReadBacklogEntries()") in 0 until open.indexOf("live?.listen()"),
        )
        assertTrue(
            "reveal must not replace an already owned queue, and a finished queue's stale key must not block it",
            "val backlogFree = !appState.ownsActiveTtsAutoReadSession(controller.group.groupIdHex)" in open &&
                "if (backlogFree && canCommit()) autoReadBacklogEntries()" in open,
        )
        assertFalse(
            "no separate foreground-return lane may compete with the live lane",
            "autoReadResumeGeneration" in effects || "LifecycleEventObserver" in effects,
        )
    }

    /** Arrivals in an open chat start a queue only when idle and visible, and never read the reader's own messages. */
    @Test
    fun liveArrivalsStartOnlyIdleVisibleIncomingSpeechAfterConsent() {
        val live = ownSource("ui/conversation/ConversationLiveAutoRead.kt")
        val flat = live.replace(Regex("\\s+"), " ")
        val start = live.functionBody("start").replace(Regex("\\s+"), " ")

        assertTrue(
            "the reader's own, invalidated and deleted messages must never be spoken",
            "!controller.isMessageMine(row.record)" in live &&
                "!row.record.invalidated" in live &&
                "row.projected?.invalidationStatus == null" in live &&
                "!controller.isMessageDeleted(row.record.messageIdHex)" in live,
        )
        assertTrue(
            "playback transitions must wake the lane, which then reads current playback rather than a batched value",
            "combine(" in flat &&
                "appState.ttsController.state," in flat &&
                "lifecycle.currentStateFlow" in flat &&
                "val playback = appState.ttsController.state.value" in live.functionBody("onChange"),
        )
        assertTrue(
            "only idle playback may start a queue; an owned queue is left to the continuation",
            "is TtsState.Idle -> ConversationLivePlayback.Idle" in flat &&
                "if (eligible && playback == ConversationLivePlayback.Idle)" in flat,
        )
        assertTrue(
            "a window detached from the live tail must not treat paged rows as arrivals",
            "attachedToLiveTail = !controller.hasMoreAfterTimeline" in flat &&
                "attachedToLiveTail && attachedBefore" in flat,
        )
        assertTrue(
            "the start must capture ownership and the playback guard before projection",
            start.indexOf("captureOwner()") in 0 until start.indexOf("project(row.record)") &&
                start.indexOf("speechStartProjectionGuard()") in 0 until start.indexOf("project(row.record)"),
        )
        assertTrue(
            "commit must recheck ownership, visibility and every row",
            "fun canCommit(): Boolean = ownerIsCurrent() && visible() && ids.all(::stillSpeakable)" in start,
        )
        val speak = live.functionBody("speak").replace(Regex("\\s+"), " ")
        val consent = speak.indexOf("appState.confirmTtsPlaybackTrust(locale)")
        assertTrue(
            "consent must come before auto-read speech, in the language it reads",
            consent >= 0 && consent < speak.indexOf("appState.speakAloudAutoRead( group, entries, locale,"),
        )
        assertTrue("live speech must claim auto-read ownership", "canCommit = canCommit" in speak)
        assertFalse("live speech must not use manual-only speech", "appState.speakAloud(" in live)
        assertTrue(
            "a stale key from a finished queue must not count as an active session",
            "ownsTtsAutoReadSession(groupIdHex) && ttsController.state.value !is TtsState.Idle" in flat,
        )
    }

    /** Notification, media-session and transport-bar Stops count as the reader's; app cleanup never does. */
    @Test
    fun onlyReaderControlsCountAsAReaderStop() {
        val flat = ownSource("ui/conversation/ConversationLiveAutoRead.kt").replace(Regex("\\s+"), " ")
        val service = ownSource("audio/tts/TtsPlaybackForegroundService.kt").replace(Regex("\\s+"), " ")

        // Reader stops: declaration, override and the two reader controls. Other callers are automatic cleanup.
        assertTrue(
            "only the reader's own Stop may silence the lane, not stops the app makes itself",
            "onStop = { appState.stopSpeaking(byReader = true) }" in ownSource("ui/conversation/TtsTransportBar.kt") &&
                "override fun stopSession() { appState.stopSpeaking() }" in service &&
                "override fun stopSessionByReader() { appState.stopSpeaking(byReader = true) }" in service &&
                "withOwnedSession { host.stopSessionByReader() }" in service &&
                "ACTION_STOP, ACTION_DISMISS -> host.stopSessionByReader()" in service &&
                "hostResolver(this)?.stopSession()" in service &&
                "owner.stopSession()" in service &&
                Regex("stopSessionByReader\\(").findAll(service).count() == 4 &&
                "cursor.observe(appState.readAloud.ttsReaderStops, visible)" in flat &&
                "if (byReader && ttsController.state.value !is TtsState.Error) ttsReaderStops++" in
                ownSource("state/AppReadAloud.kt"),
        )
    }

    /** Only the reader's own Stop or decline, or a language without a voice, keeps the live lane quiet. */
    @Test
    fun liveLaneGoesQuietOnlyForTheReaderOrAMissingVoice() {
        val live = ownSource("ui/conversation/ConversationLiveAutoRead.kt")
        val speak = live.functionBody("speak").replace(Regex("\\s+"), " ")

        assertTrue(
            "speech that began before the claim must hand the rows back rather than drop them",
            speak.indexOf("if (!playbackIsCurrent()) return LiveStart.Superseded") in 0 until
                speak.indexOf("appState.speakAloudAutoRead(") &&
                "result == LiveStart.Superseded ||" in live.functionBody("afterFailedStart") &&
                "result == LiveStart.Superseded && appState.ttsController.state.value is TtsState.Idle" in
                live.functionBody("start"),
        )
        assertTrue(
            "only a start refused for its language right now may keep the lane quiet, not an older refusal",
            "confirmed && appState.readAloud.ttsLacksVoiceFor(locale) -> LiveStart.Refused" in speak &&
                "ttsRefusedLanguageWithoutVoice" !in live &&
                "ttsEngineNeedsAcknowledgment" !in live,
        )
        assertTrue(
            "only the reader's own dismissal of the warning counts as a Stop",
            "onDismiss = { request.decline() }" in ownSource("ui/TtsPlaybackTrustWarningHost.kt") &&
                "if (question.declined) readAloud.ttsReaderStops++" in ownSource("state/TtsPlaybackTrustRequest.kt"),
        )
    }

    /** Each projected start checks ownership, then asks consent for the language it then reads in, then starts. */
    @Test
    fun projectedSpeechRequiresCurrentOwnershipAndExternalEngineConsent() {
        val effects = source("ui/conversation/ConversationTtsEffects.kt")
        val open =
            effects
                .substringAfter("LaunchedEffect(controller, chatId, transcriptReadyToReveal)")
                .substringBefore("// The process-owned continuation")
        val startCall = "appState.startAutoReadAfterConsent(controller.group.groupIdHex, entries, canCommit)"
        val capture = open.indexOf("val canCommit = captureAutoReadOwner()")
        val projected = open.indexOf("autoReadBacklogEntries()")
        assertTrue(capture >= 0 && capture < projected && projected < open.indexOf(startCall))
        assertFalse("auto-read starts only through the consent helper", "speakAloudAutoRead(" in open)
        assertTrue("if (entries.isNotEmpty()) $startCall" in open.replace(Regex("\\s+"), " "))
        // The helper asks consent for the language it then reads in, and a refused or discarded answer returns first.
        val helper = effects.functionBody("startAutoReadAfterConsent").replace(Regex("\\s+"), " ")
        assertTrue(
            "val locale = Locale.getDefault() if (!confirmTtsPlaybackTrust(locale, canCommit)) return " +
                "speakAloudAutoRead(groupIdHex, entries, locale," in helper,
        )
        assertTrue("canCommit = canCommit" in helper)
        val message = source("ui/conversation/messages/MessageBubbleReadAloud.kt").functionBody("startSpeakAloud")
        val reader = source("ui/conversation/media/TextAttachmentSpeech.kt")
        val messageConsent = message.indexOf("confirmTtsPlaybackTrust(locale, canCommit)")
        assertTrue(messageConsent in 0 until message.indexOf("speakAloudAutoRead("))
        assertTrue(reader.indexOf("confirmTtsPlaybackTrust(") in 0 until reader.indexOf("speakAloudPrepared("))
        // Long-press only captures its start; speech begins in startSpeakAloud(press = ...), which confirms first.
        val longPress = source("ui/conversation/messages/TtsLongPressStart.kt")
        assertFalse("long-press capture must not start speech itself", "speakAloud" in longPress)
        assertTrue(
            "long-press must start through the consent-gated startSpeakAloud",
            "startSpeakAloud(pressState.longPressTtsStart?.renderedHit, press = pressState.longPressTtsStart)" in
                source("ui/conversation/messages/MessageBubbleReadAloud.kt"),
        )
        // Resume (TtsController.resume) cannot reach a new connection: handle replacement stops the queue, so a
        // Paused session never survives onto an unapproved engine. Nothing to gate there.
        assertTrue("!appState.ttsEngineNeedsAcknowledgment()" in source("state/TtsAutoReadContinuation.kt"))
        val readAloud = source("state/AppReadAloud.kt")
        val replaceEngine = readAloud.functionBody("publishTtsResolution")
        val ownership = readAloud.functionBody("clearTtsPlaybackOwnership")
        val released = replaceEngine.indexOf("clearTtsPlaybackOwnership()")
        assertTrue(released in 0 until replaceEngine.indexOf("ttsController.attachEngine("))
        assertTrue("ttsAutoReadSessionKey = null" in ownership)
    }

    @Test
    fun conversationScreenDelegatesTtsOrchestrationOutOfItsGeneratedMethod() {
        val body = source("ui/conversation/ConversationScreen.kt")

        assertTrue("screen must delegate auto-read orchestration", "ConversationTtsAutoReadEffects(" in body)
        assertTrue("screen must delegate follow orchestration", "ConversationTtsFollowEffects(" in body)
        assertFalse("screen must not inline auto-read backlog work", "autoReadBacklogEntries" in body)
        assertFalse(
            "screen must not inline the TTS StateFlow collector",
            "ttsController.state.collectAsState" in body,
        )
    }

    /** Read-aloud follow keeps its keys outside the screen, and every screen event resolves ownership at call time. */
    @Test
    fun conversationScreenRoutesReadAloudFollowThroughItsKeyedHolder() {
        val screen = ownSource("ui/conversation/ConversationScreen.kt")
        val follow = ownSource("ui/conversation/ConversationReadAloudFollow.kt")

        assertTrue(
            "the holder must keep the handle's group key and be remembered on everything it holds",
            "rememberConversationTtsFollowHandle(controller.group.groupIdHex)" in follow &&
                "remember(appState, controller, handle)" in follow,
        )
        assertTrue(
            "the speech-bounds collector must keep its keys",
            "LaunchedEffect(timelineViewport, handle)" in follow.functionBody("speechBoundsEffect"),
        )
        assertTrue(
            "the follow effects must receive the holder's handle",
            "handle = handle," in follow.functionBody("followEffects"),
        )
        assertTrue(
            "each event must read session ownership when it arrives",
            listOf("suspendForDirectDrag", "onSentenceSeek", "revealCurrentPassage").all { event ->
                "appState.ownsTtsAutoReadSession(controller.group.groupIdHex)" in follow.functionBody(event)
            },
        )
        assertFalse("the screen must not bypass the holder", "ttsFollowHandle" in screen)
        assertFalse("the screen must not call the follow effects directly", "ConversationTtsFollowEffects(" in screen)
        val readingBounds = screen.indexOf("LaunchedEffect(timelineViewport, readAloudFollow.handle)")
        val speechBounds = screen.indexOf("readAloudFollow.speechBoundsEffect(timelineViewport)")
        val viewportEvidence = screen.indexOf("fun viewportEvidenceEffect()")
        assertTrue(
            "reading bounds, then speech bounds, then viewport evidence must launch in that order",
            readingBounds >= 0 && speechBounds > readingBounds && viewportEvidence > speechBounds,
        )
        val rows = ownSource("ui/conversation/ConversationTimelineItem.kt")
        assertEquals(3, Regex("""readAloudFollow\.suspendForDirectDrag\(\)""").findAll(screen + rows).count())
    }

    @Test
    fun speakFromHereClaimsAutoReadOwnershipThroughAppState() {
        val source = source("ui/conversation/messages/MessageBubbleReadAloud.kt")
        val body = source.functionBody("startSpeakAloud")
        val entries =
            source.substringAfter("suspend fun Inputs.speakFromHereEntries").substringBefore("fun startSpeakAloud")

        assertTrue(
            "speak-from-here must build bounded candidates through the shared preparation helper",
            "val entries = speakFromHereEntries(literalCode)" in body && "ttsSpeakFromHereCandidates(" in entries,
        )
        assertTrue(
            "speak-from-here must claim auto-read ownership",
            "speakAloudAutoRead(" in body,
        )
        assertFalse(
            "speak-from-here must not use manual-only speech",
            "appState.speakAloud(" in body,
        )
    }

    /** The preparing session claims the account captured before preparation, never the one active at commit. */
    @Test
    fun asynchronousSpeechOwnershipUsesTheAccountCapturedBeforePreparation() {
        val source = source("state/AppReadAloud.kt")
        val prepared = source.functionBody("speakAloudPrepared")
        val capture = prepared.indexOf("val ownerAccount = host.activeAccountRef")
        val preparation = prepared.indexOf("ttsController.speakAsync(")
        val arguments = prepared.kotlinBlockFrom(prepared.indexOf('(', preparation), "speakAsync arguments", '(', ')')
        // The trailing lambda is the onPreparing callback, run when the preparing session starts.
        val onPreparing =
            prepared.kotlinBlockFrom(
                prepared.indexOf('(', preparation) + arguments.length,
                "speakAsync onPreparing callback",
                searchForOpening = true,
            )
        val afterPreparation = prepared.substring(prepared.indexOf('(', preparation) + arguments.length)

        assertTrue("the account must be captured before preparation", capture >= 0 && preparation > capture)
        assertTrue(
            "the preparing session must claim the captured account inside its onPreparing callback",
            Regex(
                """preparingSessionId = ttsController\.state\.value\.sessionId\s+""" +
                    """ttsSpeechAccountRef = ownerAccount""",
            ).containsMatchIn(onPreparing),
        )
        assertFalse(
            "no claim may move after the start returns",
            "ttsSpeechAccountRef = ownerAccount" in afterPreparation.substringAfter(onPreparing),
        )
        assertFalse(
            "prepared speech must not claim whichever account is active later",
            "ttsSpeechAccountRef = host.activeAccountRef" in prepared,
        )
        assertTrue(
            "auto-read history ownership must use the captured account",
            "ttsHistorySession.onConversationSessionStarted(ownerAccount, groupIdHex)" in source,
        )
    }

    @Test
    fun literalCodeModeAppliesOnlyToTheSelectedSpeakFromHereEntry() {
        val source = source("ui/conversation/messages/MessageBubbleReadAloud.kt")
        val body = source.functionBody("startSpeakAloud")
        val entries =
            source.substringAfter("suspend fun Inputs.speakFromHereEntries").substringBefore("fun startSpeakAloud")

        assertTrue("the requested mode must reach preparation", "speakFromHereEntries(literalCode)" in body)
        assertTrue("the entry position must participate in mode selection", "mapIndexed" in entries)
        assertTrue("only the selected first entry may become literal code", "index == 0 && literalCode" in entries)
    }

    private fun source(relativePath: String): String = sourceFile(relativePath).motionOwnerSource()

    /** One file without the declarations moved out of it. */
    private fun ownSource(relativePath: String): String = sourceFile(relativePath).readText()

    private fun sourceFile(relativePath: String): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/$relativePath"),
            File("app/src/main/java/dev/ipf/whitenoise/android/$relativePath"),
        ).firstOrNull(File::exists) ?: error("Missing source file: $relativePath")
}
