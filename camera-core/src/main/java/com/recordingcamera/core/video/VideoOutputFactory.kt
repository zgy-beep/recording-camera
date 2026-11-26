package com.recordingcamera.core.video

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileDescriptorOutputOptions
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.OutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import android.util.Range
import com.recordingcamera.core.MediaDestination
import com.recordingcamera.core.VideoConfig
import com.recordingcamera.core.VideoQuality
import com.recordingcamera.core.storage.QuarantinedVideoLocation
import com.recordingcamera.core.storage.fileUri
import java.io.File
import java.io.IOException

/**
 * Builds the CameraX video objects and reserves wherever the MP4 has to land.
 *
 * Output allocation is separated from recording on purpose: the destination has to exist *before*
 * `start()` (CameraX hands us a file descriptor or a MediaStore row, not a path), and the caller must
 * be able to learn the final URI only after the finalizer ran.
 */
internal object VideoOutputFactory {

    fun createRecorder(
        config: VideoConfig,
        decision: VideoStabilizationPolicy.Decision,
        cameraInfo: CameraInfo?,
    ): Recorder {
        val builder = Recorder.Builder()
        builder.setAspectRatio(config.aspectRatio.cameraXAspectRatio)

        val quality = decision.quality.toCameraxQuality()
        val selector = if (decision.stabilizationEnabled) {
            QualitySelector.fromOrderedList(
                stabilizedQualityCandidates(decision.quality).map { it.toCameraxQuality() },
                FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD),
            )
        } else {
            QualitySelector.from(quality, FallbackStrategy.higherQualityOrLowerThan(quality))
        }
        builder.setQualitySelector(selector)
        // Explicit bit rate matters more than resolution for a moving scene: CameraX derives a
        // "messaging-friendly" default from the quality, which turns foliage, plates and road texture
        // into mush. The table below is the high-quality bucket of the AVC level tables.
        val bitRate = config.bitRate?.takeIf { it > 0 } ?: defaultBitRate(decision.quality)
        builder.setTargetVideoEncodingBitRate(bitRate)
        return builder.build()
    }

    internal fun defaultBitRate(quality: VideoQuality): Int = when (quality) {
        VideoQuality.LOWEST -> 4_000_000
        VideoQuality.SD -> 6_000_000
        VideoQuality.HD -> 12_000_000
        VideoQuality.FHD -> 20_000_000
        VideoQuality.UHD -> 45_000_000
        VideoQuality.HIGHEST -> 45_000_000
    }

    internal fun stabilizedQualityCandidates(quality: VideoQuality): List<VideoQuality> {
        val supported = VideoQuality.values().take(VideoQuality.FHD.ordinal + 1)
        val requested = quality.coerceAtMost(VideoQuality.FHD)
        return (requested.ordinal downTo 0).map(supported::get) +
            ((requested.ordinal + 1)..supported.lastIndex).map(supported::get)
    }

    /**
     * Caps the exposure time by pinning a frame rate floor.
     *
     * Motion blur is an exposure time problem, not a resolution problem: with a 15..30 range AE is
     * free to stretch the exposure to 1/15 s whenever the light drops, and everything that moves
     * smears. A 30 fps floor bounds the exposure at ~33 ms, which is the usable limit for a moving
     * camera, at the cost of a little more gain noise.
     */
    internal fun motionFrameRateRange(ranges: List<IntRange>): IntRange? {
        val usable = ranges.filter { it.first >= MOTION_FPS_FLOOR }
        if (usable.isEmpty()) return null
        // Highest usable ceiling: it shortens the longest exposure the sensor may pick, which is what
        // motion blur actually comes from. On a tie the narrowest range wins, so the AE has the least
        // room to wander.
        return usable.maxWithOrNull(
            compareBy<IntRange> { it.last }.thenBy { -(it.last - it.first) },
        )
    }

    const val MOTION_FPS_FLOOR = 30

    /**
     * Maps a requested frame rate onto a range the sensor actually advertises.
     *
     * `setTargetFrameRate(Range(fps, fps))` throws when the pair is not one of the advertised
     * ranges, which is how a "record at 60 fps" setting used to kill the whole recording. Asking the
     * sensor for a range it published always works; when the request cannot be honoured exactly the
     * closest advertised range is used and the caller still gets video at a sane rate.
     */
    internal fun clampToSupported(fps: Int, ranges: List<IntRange>): IntRange? {
        if (fps <= 0) return null
        val exact = ranges.filter { fps in it }.minWithOrNull(
            compareBy<IntRange> { it.last - it.first }.thenBy { it.last },
        )
        if (exact != null) return exact
        return ranges.minByOrNull { range ->
            when {
                fps < range.first -> range.first - fps
                fps > range.last -> fps - range.last
                else -> 0
            }
        }
    }

    @OptIn(markerClass = [ExperimentalCamera2Interop::class])
    fun createVideoCapture(
        recorder: Recorder,
        config: VideoConfig,
        decision: VideoStabilizationPolicy.Decision,
        rotation: Int,
        opticalStabilizationSupported: Boolean,
        frameRateRanges: List<IntRange>,
    ): VideoCapture<Recorder> {
        val builder = VideoCapture.Builder(recorder).setTargetRotation(rotation)
        if (decision.stabilizationEnabled) {
            builder.setVideoStabilizationEnabled(true)
        }

        // Video never asked for OIS: the electronic stabiliser crops and shifts the frame, which
        // hides shake but also softens detail and cannot fix motion blur. Turning the lens stabiliser
        // on as well is the cheapest sharpness win available here.
        val extender = Camera2Interop.Extender<VideoCapture<Recorder>>(builder)
        if (opticalStabilizationSupported) {
            extender.setCaptureRequestOption(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON,
            )
        }
        // Every frame rate request goes through the advertised ranges instead of
        // `setTargetFrameRate`, which throws on a pair the device does not publish.
        val requested = decision.frameRate?.takeIf { it > 0 }
        val capped = requested?.let { clampToSupported(it, frameRateRanges) }
            ?: motionFrameRateRange(frameRateRanges)
        capped?.let { range ->
            extender.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                Range(range.first, range.last),
            )
        }
        return builder.build()
    }

    fun allocate(context: Context, destination: MediaDestination, displayName: String): AllocatedVideoOutput =
        when (destination) {
            is MediaDestination.AppPrivate -> AppPrivateOutput(
                StorageErrorPolicy.prepareFile(File(context.filesDir, "camera-core/videos/$displayName")),
            )

            is MediaDestination.Gallery -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                StorageErrorPolicy.prepareMediaStore(displayName)
                MediaStoreOutput.create(context.contentResolver, displayName, destination.normalizedRelativePath())
            } else {
                LegacyGalleryOutput(
                    context,
                    StorageErrorPolicy.prepareFile(
                        File(
                            Environment.getExternalStorageDirectory(),
                            "${destination.normalizedRelativePath()}/$displayName",
                        ),
                    ),
                )
            }

            is MediaDestination.DocumentTree -> DocumentTreeOutput.create(
                context.contentResolver,
                destination.treeUri,
                destination.folderName,
                displayName,
            )
        }

    private fun MediaDestination.Gallery.normalizedRelativePath(): String =
        relativePath.trim().trim('/').ifEmpty { "Movies/RecordingCamera" }

    private fun VideoQuality.toCameraxQuality(): Quality = when (this) {
        VideoQuality.LOWEST -> Quality.LOWEST
        VideoQuality.SD -> Quality.SD
        VideoQuality.HD -> Quality.HD
        VideoQuality.FHD -> Quality.FHD
        VideoQuality.UHD -> Quality.UHD
        VideoQuality.HIGHEST -> Quality.HIGHEST
    }
}

/** A reserved recording destination that knows how to finalise, roll back or quarantine itself. */
internal abstract class AllocatedVideoOutput {
    abstract val options: OutputOptions
    abstract val displayName: String

    /** The URI the caller should publish if the finaliser resolves nothing better. */
    abstract val expectedUri: Uri?

    abstract fun finalize(success: Boolean, resolvedUri: Uri?)
    abstract fun quarantine(resolvedUri: Uri?): QuarantinedVideoLocation
}

internal class AppPrivateOutput(internal val file: File) : AllocatedVideoOutput() {
    override val options: OutputOptions = FileOutputOptions.Builder(file).build()
    override val displayName: String = file.name
    override val expectedUri: Uri get() = fileUri(file)

    override fun finalize(success: Boolean, resolvedUri: Uri?) {
        if (!success && file.exists() && !file.delete()) {
            throw IOException("could not delete ${file.absolutePath}")
        }
    }

    override fun quarantine(resolvedUri: Uri?): QuarantinedVideoLocation =
        quarantineFile(file, displayName)
}

internal class LegacyGalleryOutput(
    private val context: Context,
    internal val file: File,
) : AllocatedVideoOutput() {
    override val options: OutputOptions = FileOutputOptions.Builder(file).build()
    override val displayName: String = file.name
    override val expectedUri: Uri get() = fileUri(file)

    override fun finalize(success: Boolean, resolvedUri: Uri?) {
        if (!success) {
            if (file.exists() && !file.delete()) throw IOException("could not delete ${file.absolutePath}")
            return
        }
        // Pre-Q there is no MediaStore row until the file is scanned.
        android.media.MediaScannerConnection.scanFile(
            context,
            arrayOf(file.absolutePath),
            arrayOf("video/mp4"),
            null,
        )
    }

    override fun quarantine(resolvedUri: Uri?): QuarantinedVideoLocation =
        quarantineFile(file, displayName)
}

private fun quarantineFile(file: File, displayName: String): QuarantinedVideoLocation {
    if (!file.exists()) return QuarantinedVideoLocation(displayName, null, null)
    val target = File(file.parentFile, "${file.name}.invalid")
    if (target.exists() || !file.renameTo(target)) {
        throw IOException("could not quarantine ${file.absolutePath}")
    }
    return QuarantinedVideoLocation(displayName, fileUri(target), target)
}

internal class MediaStoreOutput private constructor(
    private val resolver: ContentResolver,
    override val displayName: String,
    override val expectedUri: Uri,
    private val descriptor: ParcelFileDescriptor,
) : AllocatedVideoOutput() {

    override val options: OutputOptions = FileDescriptorOutputOptions.Builder(descriptor).build()

    override fun finalize(success: Boolean, resolvedUri: Uri?) {
        if (!success) {
            try {
                descriptor.close()
            } finally {
                resolver.delete(expectedUri, null, null)
            }
            return
        }
        descriptor.close()
        val updated = resolver.update(
            expectedUri,
            ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
            null,
            null,
        )
        if (updated != 1) throw IOException("could not publish $displayName")
    }

    override fun quarantine(resolvedUri: Uri?): QuarantinedVideoLocation {
        descriptor.close()
        val updated = resolver.update(
            expectedUri,
            ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 1) },
            null,
            null,
        )
        if (updated != 1) throw IOException("could not quarantine $displayName")
        return QuarantinedVideoLocation(displayName, expectedUri, null)
    }

    companion object {
        fun create(resolver: ContentResolver, displayName: String, relativePath: String): MediaStoreOutput {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, relativePath)
                put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            // CameraX receives only the fd, so it cannot clear IS_PENDING before validation.
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("could not reserve $displayName")
            var descriptor: ParcelFileDescriptor? = null
            try {
                descriptor = resolver.openFileDescriptor(uri, "rw")
                    ?: throw IOException("could not open $displayName for writing")
                return MediaStoreOutput(resolver, displayName, uri, descriptor)
            } catch (error: Throwable) {
                runCatching { descriptor?.close() }.exceptionOrNull()?.let(error::addSuppressed)
                runCatching { resolver.delete(uri, null, null) }.exceptionOrNull()?.let(error::addSuppressed)
                throw error
            }
        }
    }
}

internal class DocumentTreeOutput private constructor(
    private val resolver: ContentResolver,
    private val documentUri: Uri,
    private val descriptor: ParcelFileDescriptor,
) : AllocatedVideoOutput() {

    override val options: OutputOptions = FileDescriptorOutputOptions.Builder(descriptor).build()
    override val displayName: String = documentUri.lastPathSegment?.substringAfterLast(':') ?: "video.mp4"
    override val expectedUri: Uri get() = documentUri

    override fun finalize(success: Boolean, resolvedUri: Uri?) {
        val closeError = runCatching { descriptor.close() }.exceptionOrNull()
        val deleteError = if (success) null else runCatching {
            DocumentsContract.deleteDocument(resolver, documentUri)
        }.exceptionOrNull()
        if (closeError != null) {
            deleteError?.let(closeError::addSuppressed)
            throw closeError
        }
        if (deleteError != null) throw deleteError
    }

    override fun quarantine(resolvedUri: Uri?): QuarantinedVideoLocation {
        val closeError = runCatching { descriptor.close() }.exceptionOrNull()
        val renamedUri = try {
            DocumentsContract.renameDocument(resolver, documentUri, "$displayName.invalid")
                ?: throw IOException("could not quarantine $displayName")
        } catch (error: Throwable) {
            closeError?.let(error::addSuppressed)
            throw error
        }
        if (closeError != null) throw closeError
        return QuarantinedVideoLocation(displayName, renamedUri, null)
    }

    companion object {
        private const val MIME_TYPE = "video/mp4"
        private const val MIME_TYPE_DIR = DocumentsContract.Document.MIME_TYPE_DIR

        fun create(
            resolver: ContentResolver,
            treeUri: Uri,
            folderName: String,
            displayName: String,
        ): AllocatedVideoOutput {
            val treeDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
            val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocumentId)
            val folderUri = findOrCreateFolder(resolver, treeUri, rootUri, folderName)
            val documentUri = DocumentsContract.createDocument(resolver, folderUri, MIME_TYPE, displayName)
                ?: throw IOException("could not create $displayName in $folderName")
            val descriptor = try {
                resolver.openFileDescriptor(documentUri, "rw")
            } catch (error: Throwable) {
                runCatching { DocumentsContract.deleteDocument(resolver, documentUri) }
                    .exceptionOrNull()?.let(error::addSuppressed)
                throw error
            } ?: throw IOException("could not open $displayName for writing").also { error ->
                if (!DocumentsContract.deleteDocument(resolver, documentUri)) {
                    error.addSuppressed(IOException("could not roll back $displayName"))
                }
            }
            return DocumentTreeOutput(resolver, documentUri, descriptor)
        }

        private fun findOrCreateFolder(
            resolver: ContentResolver,
            treeUri: Uri,
            parentUri: Uri,
            name: String,
        ): Uri {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, DocumentsContract.getDocumentId(parentUri))
            resolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val documentId = cursor.getString(0)
                    val displayName = cursor.getString(1)
                    val mimeType = cursor.getString(2)
                    if (displayName == name && mimeType == MIME_TYPE_DIR) {
                        return DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
                    }
                }
            } ?: throw IOException("document provider returned no cursor for $name")
            return DocumentsContract.createDocument(resolver, parentUri, MIME_TYPE_DIR, name)
                ?: throw IOException("could not create folder $name")
        }
    }
}
