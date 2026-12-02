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
            "auto-read row must hide without a usable engine",
            "if (appState.ttsHasUsableEngine)" in body,
        )
    }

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
            "speakAloudAutoRead(" in openEffect,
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
    fun notificationTranscriptRevealOwnsOpenLiveAndResumeAutoRead() {
        val effects = source("ui/conversation/ConversationTtsEffects.kt").replace(Regex("\\s+"), " ")
        val screen = source("ui/conversation/ConversationScreen.kt").replace(Regex("\\s+"), " ")

        assertTrue(
            "the screen must pass the same reveal owner used by paint and accessibility",
            "transcriptReadyToReveal = transcriptReadyToReveal" in screen,
        )
        assertTrue(
            "open-time auto-read must restart only for a revealed transcript",
            effects
                .split("LaunchedEffect(controller, chatId, transcriptReadyToReveal)")
                .size == 2,
        )
        assertTrue(
            "the open-time lane must delegate its live start to the conversation topic file",
            "ConversationLiveAutoReadEffect(" in effects,
        )
        val live = source("ui/conversation/ConversationLiveAutoRead.kt")
        assertTrue(
            "the live lane must own exactly one reveal-keyed listener",
            live.split("LaunchedEffect(controller, chatId, transcriptReadyToReveal)").size == 2,
        )
        assertTrue(
            "the live lane must observe playback transitions, not read StateFlow.value in a snapshot",
            "speech.state.collect { observedSpeech.value = it }" in live &&
                "snapshotFlow {" in live &&
                ".state.value" !in live.substringAfter("snapshotFlow {").substringBefore("}.collect"),
        )
        assertTrue(
            "the live lane may only start an idle queue and never replace owned or manual speech",
            "val idle = state as? TtsState.Idle ?: return" in live &&
                "appState.ownsTtsAutoReadSession(group)) return" in live,
        )
        assertTrue(
            "the live lane must respect the effective auto-read opt-in, account and visible chat",
            "appState.isConversationAutoRead(group)" in live &&
                "accountIsCurrent()" in live &&
                "appState.isConversationReadVisible(account.orEmpty(), group)" in live,
        )
        assertTrue(
            "the live lane must fail closed before projecting speech",
            "if (!transcriptReadyToReveal) return@LaunchedEffect" in live &&
                "confirmTtsPlaybackTrust(::stillOurs)" in live,
        )
        assertTrue(
            "foreground-return auto-read must retry when the withheld transcript reveals",
            "LaunchedEffect(controller, chatId, autoReadResumeGeneration, transcriptReadyToReveal)" in effects,
        )
        assertTrue(
            "a hidden or cancelled resume generation must not replay when reveal changes",
            "handledAutoReadResumeGeneration = autoReadResumeGeneration" in effects,
        )
        assertTrue(
            "open and resume speech must fail closed before their cancellable projection work",
            effects
                .split("if (!transcriptReadyToReveal) return@LaunchedEffect")
                .size > 2,
        )
        assertTrue(
            "reveal must not replace an already owned background queue",
            "if (appState.ownsTtsAutoReadSession(controller.group.groupIdHex)) return@LaunchedEffect" in effects,
        )
    }

    @Test
    fun projectedSpeechRequiresCurrentOwnershipAndExternalEngineConsent() {
        val effects = source("ui/conversation/ConversationTtsEffects.kt")
        val open =
            effects
                .substringAfter("LaunchedEffect(controller, chatId, transcriptReadyToReveal)")
                .substringBefore("// The process-owned continuation")
        val resume =
            effects
                .substringAfter("LaunchedEffect(controller, chatId, autoReadResumeGeneration")
                .substringBefore("internal fun ConversationTtsFollowEffects")
        for ((effect, projection) in listOf(open to "autoReadBacklogEntries()", resume to "withTimeoutOrNull(")) {
            val capture = effect.indexOf("val canCommit = captureAutoReadOwner()")
            val projected = effect.indexOf(projection)
            val consent = effect.indexOf("confirmTtsPlaybackTrust(canCommit)")
            val start = effect.indexOf("speakAloudAutoRead(")
            assertTrue(capture >= 0 && capture < projected && projected < consent && consent < start)
            assertTrue("canCommit = canCommit" in effect)
        }
        // A refused or discarded consent result must leave the effect before any start call.
        val openGate = open.replace(Regex("\\s+"), " ")
        assertTrue(
            "open-time start must sit inside the consent condition",
            "if (entries.isNotEmpty() && appState.confirmTtsPlaybackTrust(canCommit)) { appState.speakAloudAutoRead(" in
                openGate,
        )
        assertTrue(
            "resume start must follow an early return on refused consent",
            "if (!appState.confirmTtsPlaybackTrust(canCommit)) return@LaunchedEffect appState.speakAloudAutoRead(" in
                resume.replace(Regex("\\s+"), " "),
        )
        val message = source("ui/conversation/messages/MessageBubbleReadAloud.kt").functionBody("startSpeakAloud")
        val reader = source("ui/conversation/media/TextAttachmentSpeech.kt")
        val messageConsent = message.indexOf("confirmTtsPlaybackTrust(canCommit)")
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
        assertEquals(3, Regex("""readAloudFollow\.suspendForDirectDrag\(\)""").findAll(screen).count())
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
