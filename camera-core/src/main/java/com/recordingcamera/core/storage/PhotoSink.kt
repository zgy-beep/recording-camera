package com.recordingcamera.core.storage

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import com.recordingcamera.core.CameraLens
import com.recordingcamera.core.MediaDestination
import com.recordingcamera.core.SavedPhoto
import com.recordingcamera.core.photo.PhotoSaveStore
import java.io.File

/** Destination for still images. Implementations must be safe to call from a background thread. */
interface PhotoSink {
    /** Moves or copies [source] into the destination and removes the temporary source on success. */
    suspend fun store(
        source: File,
        displayName: String,
        lens: CameraLens,
        capturedAtMillis: Long,
    ): SavedPhoto

    /** Finds a previously published output; the display name contains its stable capture ID. */
    suspend fun findExisting(
        displayName: String,
        lens: CameraLens,
        capturedAtMillis: Long,
    ): SavedPhoto? = null

    /** Best effort removal of a previously stored image. */
    suspend fun discard(photo: SavedPhoto) = Unit
}

internal data class StoredPhoto(
    val uri: String,
    val displayName: String,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val filePath: String?,
)

internal fun StoredPhoto.toSavedPhoto(lens: CameraLens, capturedAtMillis: Long): SavedPhoto = SavedPhoto(
    uri = uri.toUri(),
    displayName = displayName,
    sizeBytes = sizeBytes,
    width = width,
    height = height,
    capturedAtMillis = capturedAtMillis,
    lens = lens,
    file = filePath?.let(::File),
)

internal class SinkPhotoSaveStore(private val context: Context) : PhotoSaveStore {
    override suspend fun findExisting(
        entry: PendingPhotoJournal.Entry,
        destination: MediaDestination,
    ): StoredPhoto? {
        val sink = PhotoSinks.create(context, destination)
        val lens = CameraLens.values().firstOrNull { it.name == entry.lensName } ?: CameraLens.BACK
        val existing = if (sink is DocumentTreePhotoSink) {
            sink.findExisting(entry.displayName, lens, entry.capturedAtMillis, File(entry.temporaryPath))
        } else {
            sink.findExisting(entry.displayName, lens, entry.capturedAtMillis)
        }
        return existing?.toStoredPhoto()
    }

    override suspend fun store(
        entry: PendingPhotoJournal.Entry,
        source: File,
        destination: MediaDestination,
    ): StoredPhoto = PhotoSinks.create(context, destination).store(
        source = source,
        displayName = entry.displayName,
        lens = CameraLens.values().firstOrNull { it.name == entry.lensName } ?: CameraLens.BACK,
        capturedAtMillis = entry.capturedAtMillis,
    ).toStoredPhoto()

    private fun SavedPhoto.toStoredPhoto(): StoredPhoto = StoredPhoto(
        uri = uri.toString(),
        displayName = displayName,
        sizeBytes = sizeBytes,
        width = width,
        height = height,
        filePath = file?.absolutePath,
    )
}

internal object PhotoSinks {
    fun create(context: Context, destination: MediaDestination): PhotoSink = when (destination) {
        MediaDestination.AppPrivate -> InternalPhotoSink(context)
        is MediaDestination.Gallery -> GalleryPhotoSink(context, destination.relativePath)
        is MediaDestination.DocumentTree -> DocumentTreePhotoSink(context, destination)
    }
}

/** Pending captures never participate in Auto Backup or device-to-device restore. */
internal fun pendingCaptureDirectory(context: Context): File =
    File(context.noBackupFilesDir, "camera-core/pending")

internal object MediaProbe {
    fun imageSize(file: File): Pair<Int, Int> {
        val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.absolutePath, options)
        val width = options.outWidth.coerceAtLeast(0)
        val height = options.outHeight.coerceAtLeast(0)
        return width to height
    }
}

internal fun fileUri(file: File): Uri = Uri.fromFile(file)
