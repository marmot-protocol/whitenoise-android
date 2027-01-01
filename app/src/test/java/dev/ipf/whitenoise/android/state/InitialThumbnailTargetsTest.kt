package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.ui.conversation.nostr.eventCardTimelineRecord
import org.junit.Assert.assertEquals
import org.junit.Test

class InitialThumbnailTargetsTest {
    /** The newest rows' still images come first whatever the page order, and only up to the limit. */
    @Test
    fun newestStillImagesComeFirstUpToTheLimit() {
        val records = listOf(imageRow("old", 1uL), imageRow("new", 3uL), imageRow("middle", 2uL))

        val targets = initialPresentationThumbnailTargets(records, maxAttachments = 2)

        assertEquals(listOf("new", "middle"), targets.map { it.messageIdHex })
    }

    /**
     * Deleted rows and animated images are not read, while a video's saved poster is, so a clip on the phone shows its
     * picture at once (#5974); protocol attachment indexes are kept.
     */
    @Test
    fun onlyLiveStillImagesAreReadWithTheirProtocolIndex() {
        val video = reference(1).copy(mediaType = "video/mp4", fileName = "clip.mp4")
        val gif = reference(2).copy(mediaType = "image/gif", fileName = "loop.gif")
        val mixed =
            eventCardTimelineRecord("mixed", "", timelineAt = 2uL)
                .copy(media = MessageAttachments.acceptedOutcomes(listOf(video, gif, reference(3))))
        val deleted = imageRow("deleted", 3uL).copy(deleted = true)

        val targets = initialPresentationThumbnailTargets(listOf(mixed, deleted))

        assertEquals(
            listOf(InitialThumbnailTarget("mixed", 0, video), InitialThumbnailTarget("mixed", 2, reference(3))),
            targets,
        )
    }

    /** Stills of HTML files are read with the photos, and no other file is. */
    @Test
    fun htmlFilesAreReadWithThePhotos() {
        val page = reference(0).copy(mediaType = "text/html", fileName = "page.html")
        val pdf = reference(1).copy(mediaType = "application/pdf", fileName = "paper.pdf")
        val files =
            eventCardTimelineRecord("files", "", timelineAt = 2uL)
                .copy(media = MessageAttachments.acceptedOutcomes(listOf(pdf, page)))
        val records = listOf(files, imageRow("photo", 1uL))

        val targets = initialPresentationThumbnailTargets(records) { _, _ -> true }

        assertEquals(
            listOf(InitialThumbnailTarget("files", 1, page), InitialThumbnailTarget("photo", 0, reference(0))),
            targets,
        )
    }

    /** HTML files nobody opened have nothing to read, so however many there are, the photo above them is read. */
    @Test
    fun unopenedHtmlFilesLeaveTheRoomToPhotos() {
        val page = reference(0).copy(mediaType = "text/html", fileName = "page.html")
        val files =
            List(8) { index ->
                eventCardTimelineRecord("file$index", "", timelineAt = 2uL + index.toULong())
                    .copy(media = MessageAttachments.acceptedOutcomes(listOf(page)))
            }

        val targets =
            initialPresentationThumbnailTargets(files + imageRow("photo", 1uL)) { message, _ -> message == "file3" }

        assertEquals(listOf("file3", "photo"), targets.map { it.messageIdHex })
    }

    /** Only an album's visible frames are read, so its hidden photos never displace a visible older photo. */
    @Test
    fun hiddenAlbumPhotosDoNotDisplaceVisiblePhotos() {
        val video = reference(0).copy(mediaType = "video/mp4", fileName = "clip.mp4")
        val album =
            eventCardTimelineRecord("album", "", timelineAt = 2uL)
                .copy(media = MessageAttachments.acceptedOutcomes(listOf(video) + List(6) { reference(it + 1) }))
        val single = imageRow("single", 1uL)

        val targets = initialPresentationThumbnailTargets(listOf(single, album))

        assertEquals(
            listOf("album" to 0, "album" to 1, "album" to 2, "album" to 3, "album" to 4, "single" to 0),
            targets.map { it.messageIdHex to it.attachmentIndex },
        )
    }

    /** A received row carrying one synthetic still image. */
    private fun imageRow(
        id: String,
        timelineAt: ULong,
    ): TimelineMessageRecordFfi =
        eventCardTimelineRecord(id, "", timelineAt = timelineAt)
            .copy(media = MessageAttachments.acceptedOutcomes(listOf(reference(0))))
}
