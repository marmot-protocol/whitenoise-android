package dev.ipf.whitenoise.android.ui.conversation

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** A photo picker's provider whose picks can stall while they are read, or refuse to be read at all. */
internal class PickedPhotoProvider : ContentProvider() {
    /** Adds a pick named [name] of [mediaType] and returns its URI; a photo is a real PNG [width] pixels wide. */
    fun add(
        name: String,
        width: Int = 40,
        mediaType: String = "image/png",
    ): Uri {
        val file = File(requireNotNull(context).cacheDir, "picked-$name")
        val bitmap = Bitmap.createBitmap(width, 30, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFF336699.toInt())
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        types[name] = mediaType
        return Uri.parse("content://$AUTHORITY/$name")
    }

    /** Adds a detailed camera JPEG named [name], [width] pixels wide and taken upright, so its tag turns it. */
    fun addRotated(
        name: String,
        width: Int,
    ): Uri {
        val file = File(requireNotNull(context).cacheDir, "picked-$name")
        val random = Random(width)
        val pixels = IntArray(width * ROTATED_HEIGHT) { random.nextInt() or OPAQUE }
        val bitmap = Bitmap.createBitmap(pixels, width, ROTATED_HEIGHT, Bitmap.Config.ARGB_8888)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, ROTATED_QUALITY, it) }
        bitmap.recycle()
        ExifInterface(file).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, "${ExifInterface.ORIENTATION_ROTATE_90}")
            saveAttributes()
        }
        types[name] = "image/jpeg"
        return Uri.parse("content://$AUTHORITY/$name")
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? = types[uri.lastPathSegment]

    /** Waits its turn at [stall], then opens the pick unless [refused] holds its name. */
    override fun openFile(
        uri: Uri,
        mode: String,
    ): ParcelFileDescriptor {
        opens.incrementAndGet()
        stall?.acquire()
        val name = requireNotNull(uri.lastPathSegment)
        download(name)
        if (name in refused) throw FileNotFoundException(name)
        val file = File(requireNotNull(context).cacheDir, "picked-$name")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    /** Blocks through the pick's download, deaf to cancellation as a cloud provider can be; later opens are fast. */
    private fun download(name: String) {
        val millis = downloads[name] ?: return
        CountDownLatch(1).awaitUninterruptibly(millis, TimeUnit.MILLISECONDS)
        downloads.remove(name)
    }

    /** Reports the pick's size, as the system picker does. */
    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor =
        MatrixCursor(arrayOf(OpenableColumns.SIZE)).apply {
            addRow(arrayOf(File(requireNotNull(context).cacheDir, "picked-${uri.lastPathSegment}").length()))
        }

    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ) = null

    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?,
    ) = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ) = 0

    companion object {
        const val AUTHORITY = "picked.photos.test"
        private val types = ConcurrentHashMap<String, String>()

        /** The picks the provider refuses to open, as after its grant ended. */
        val refused: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** How many milliseconds each pick is downloaded for inside its open, until one open has finished. */
        val downloads = ConcurrentHashMap<String, Long>()

        /** How often a pick was opened, counted before the open can stall. */
        val opens = AtomicInteger()

        /** Holds reads back, and lets the longest waiting one go per permit; null reads at once. */
        @Volatile
        var stall: Semaphore? = null

        /** Holds every read from now on. */
        fun stallReads() {
            stall = Semaphore(0, true)
        }

        /** Whether a read is waiting to be let go. */
        val readsHeld: Boolean
            get() = stall?.hasQueuedThreads() == true

        /** Lets waiting reads go and holds none from now on. */
        fun stopStalling() {
            releaseReads()
            stall = null
        }

        /** Lets every read go, waiting ones included. */
        fun releaseReads() {
            stall?.release(MANY_READS)
        }

        private const val MANY_READS = 10_000

        /** How high an [addRotated] photo is stored; turned upright, this is its width. */
        const val ROTATED_HEIGHT = 2_400
        private const val ROTATED_QUALITY = 60
        private const val OPAQUE = 0xFF shl 24

        /** Returns the provider to a working one with no picks. */
        fun reset() {
            stopStalling()
            types.clear()
            refused.clear()
            downloads.clear()
            opens.set(0)
        }
    }
}
