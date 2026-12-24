package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.io.FilterOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A MediaStore stand-in that records the pending insert, the publishing update and any delete, writing the entry's
 * bytes to [outputFile]. [onWrite] runs before each write, so a test can hold the copy part-way through.
 */
internal class RecordingMediaProvider(
    private val outputFile: File,
    private val resolver: ContentResolver,
) : ContentProvider() {
    @Volatile var insertedCollection: Uri? = null
        private set

    @Volatile var insertedValues: ContentValues? = null
        private set

    @Volatile var insertCount: Int = 0
        private set

    @Volatile var updatedValues: ContentValues? = null
        private set

    @Volatile var outputFailure: Throwable? = null

    @Volatile var writeFailure: Throwable? = null

    @Volatile var onWrite: (() -> Unit)? = null

    @Volatile var updateResult: Int = 1

    @Volatile var deleteCount: Int = 0
        private set

    @Volatile var outputCloseCount: Int = 0
        private set

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? = null

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ): Uri {
        insertCount += 1
        insertedCollection = uri
        insertedValues = values?.let(::ContentValues)
        val inserted = uri.buildUpon().appendPath("1").build()
        shadowOf(resolver)
            .registerOutputStreamSupplier(inserted) {
                outputFailure?.let { throw it }
                object : FilterOutputStream(outputFile.outputStream()) {
                    override fun write(
                        buffer: ByteArray,
                        offset: Int,
                        length: Int,
                    ) {
                        onWrite?.invoke()
                        writeFailure?.let { throw it }
                        super.write(buffer, offset, length)
                    }

                    override fun close() {
                        try {
                            super.close()
                        } finally {
                            outputCloseCount += 1
                        }
                    }
                }
            }
        return inserted
    }

    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int {
        deleteCount += 1
        return 1
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int {
        updatedValues = values?.let(::ContentValues)
        return updateResult
    }
}

/** Holds a MediaStore copy part-way until [release], so a test can change the save's owner while it writes. */
internal class MediaStoreWriteBarrier {
    private val started = CountDownLatch(1)
    private val released = CountDownLatch(1)

    /** Blocks the writing thread until [release]; installed as [RecordingMediaProvider.onWrite]. */
    fun hold() {
        started.countDown()
        check(released.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "write was never released" }
    }

    /** Waits until the copy is inside its first write. */
    fun awaitWriting() {
        check(started.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "write never started" }
    }

    /** Lets the held copy finish. */
    fun release() = released.countDown()

    private companion object {
        const val BARRIER_TIMEOUT_SECONDS = 10L
    }
}
