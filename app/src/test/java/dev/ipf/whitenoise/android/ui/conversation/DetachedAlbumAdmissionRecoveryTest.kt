package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.authoritativeRoster
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.emptyMarkdownDocument
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaImetaTag
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.memberSnapshot
import dev.ipf.whitenoise.android.state.DetachedAlbumDestination
import dev.ipf.whitenoise.android.state.DraftUploadEngine
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.acceptedUploadResult
import dev.ipf.whitenoise.android.state.attachmentCollections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.atomic.AtomicBoolean

/** Exercise the real caption watcher and native admission path, including the token lookup after refusal. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DetachedAlbumAdmissionRecoveryTest {
    /** A revision conflict during admission returns the untranslated words once, leaving both photos saved. */
    @Test
    fun upgradeDuringAdmissionReturnsOneCaption() = refuse()

    /** A group transition is final only after the original chat resolves to its joined successor. */
    @Test
    fun disbandingDuringAdmissionReturnsOneCaption() = refuse(disbanding = true)

    /** An unavailable lookup leaves the original token in charge of both photos and the dictated words. */
    @Test
    fun failedProbeDoesNotGiveAwayTheCaption() = refuse(probeFails = true)

    /** Keep the upload deterministic but pass publication through the production controller and journal. */
    private fun refuse(
        probeFails: Boolean = false,
        disbanding: Boolean = false,
    ) {
        val engine = DraftUploadEngine(null)
        val changed = AtomicBoolean()
        earlyPhotoConversation(runtime = AppMarmotRuntime("test", engine.marmot)) { fixture ->
            fixture.leaveWith(this, photos = 2)
            val original = fixture.draftRows.map { it.id }
            val successor = fixture.controller.group.copy(groupIdHex = "ba".repeat(16))
            val resolve = { if (changed.get()) successor else fixture.controller.group }
            val sender = fixture.admissionSender()
            fixture.state.detachedStagedSends.reads =
                DetachedChatReads(
                    sender = { _, _ -> sender },
                    group = { _, _ -> resolve() },
                    reply = { _, _, _ -> null },
                )
            engine.onAdmission = {
                changed.set(true)
                engine.rejectStatusProbe = probeFails
                if (disbanding) throw MarmotKitException.GroupDisbanding(fixture.group)
                throw MarmotKitException.MessageDraftRevisionConflict()
            }
            // The in-memory photo gateway has no opaque revision. Supply the native engine's revision at handover.
            val bindRevision = {
                val caption = requireNotNull(fixture.operation?.liveCaption)
                caption.destination = DetachedAlbumDestination(fixture.group, engine.revision, "", null) { resolve() }
            }
            assertTrue(fixture.dictate(this, translation = "translated", whenPending = bindRevision).await())
            val notices = fixture.state.attachmentCollections.retiredDictations
            if (probeFails) {
                awaitUntil("failed status lookup") {
                    sender.controller.optimisticMessages.values.any { it.status == MessageStatus.Failed }
                }
                val chunk = requireNotNull(fixture.operation).chunks.single()
                assertTrue(chunk.admissionUnresolved)
                val failed = sender.controller.optimisticMessages.values.single()
                assertEquals(failed.record.messageIdHex, chunk.clientToken)
                assertTrue(fixture.followsACollection)
                assertTrue(notices.words.value.isEmpty())
            } else {
                awaitUntil("original words recovered") { notices.words.value.isNotEmpty() }
                assertFalse(fixture.followsACollection)
                assertNull(fixture.operation)
                assertTrue(sender.controller.optimisticMessages.isEmpty())
                val notice = notices.words.value.single()
                assertEquals("spoken", notice.text)
                assertEquals(successor.groupIdHex, notice.group)
            }
            assertEquals(1, engine.calls.count { it == "admit" })
            assertTrue("localSendStatus" in engine.calls.dropWhile { it != "admit" })
            assertNull(engine.admittedToken)
            assertEquals(original, fixture.draftRows.map { it.id })
        }
    }

    /** Stub media transfer only. A custom publisher would bypass the journal's native admission gate. */
    private fun EarlyPhotoFixture.admissionSender(): ConversationMediaSender {
        val closed =
            ConversationController(
                appState = state,
                initialGroup = controller.group,
                initialMemberSnapshot = memberSnapshot(),
                groupRosterReader = { _, _ -> authoritativeRoster() },
                mediaUploader = { _, _, request -> acceptedUploadResult(request.attachments.size) },
                mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
                markdownParser = { emptyMarkdownDocument() },
            )
        closed.retryMembers()
        return ConversationMediaSender(state, closed, state.appContext, fileBackedLimits = { null }) {}
    }
}
