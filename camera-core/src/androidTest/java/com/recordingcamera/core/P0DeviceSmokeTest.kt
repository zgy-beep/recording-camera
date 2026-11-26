package com.recordingcamera.core

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.rule.GrantPermissionRule
import com.recordingcamera.core.storage.QuarantinedVideoStore
import com.recordingcamera.core.util.SimpleLifecycleOwner
import com.recordingcamera.core.util.awaitValue
import com.recordingcamera.core.video.AppPrivateOutput
import com.recordingcamera.core.video.CameraXVideoRecordingGateway
import com.recordingcamera.core.video.MediaExtractorVideoOutputValidator
import com.recordingcamera.core.video.VideoOutputFactory
import com.recordingcamera.core.video.VideoRecordingEvent
import com.recordingcamera.core.video.VideoRecordingHandle
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class P0DeviceSmokeTest {
    @get:Rule
    val cameraPermission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    @Test
    fun privateRecordingIsFinalizedAndPlayable() = runBlocking {
        val context = targetContext()
        assumeCamera(context)
        val core = CameraCore(context)
        var saved: SavedVideo? = null
        try {
            core.openForDeviceTest(deviceConfig())
            saved = core.recordForDeviceTest(durationMillis = 2_000L)
            assertTrue(saved.sizeBytes > 0L)
            assertVideoPlayable(context, saved)
            assertTrue(core.closeAndAwait(15_000L))
        } finally {
            withContext(Dispatchers.Main) { core.close() }
            saved?.let { deleteVideo(context, it) }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.Q)
    fun mediaStoreRecordingIsPublishedWithSizeAndWithoutPendingFlag() = runBlocking {
        val context = targetContext()
        assumeCamera(context)
        val destination = MediaDestination.Gallery("Movies/CameraCoreP0")
        val core = CameraCore(context)
        var saved: SavedVideo? = null
        try {
            core.openForDeviceTest(deviceConfig(destination))
            saved = core.recordForDeviceTest(durationMillis = 2_000L)
            val video = saved
            assertEquals(ContentResolver.SCHEME_CONTENT, video.uri.scheme)
            context.contentResolver.query(
                video.uri,
                arrayOf(
                    MediaStore.Video.Media.IS_PENDING,
                    MediaStore.Video.Media.SIZE,
                ),
                null,
                null,
                null,
            ).use { cursor ->
                assertNotNull("MediaStore must return the recording created by this test", cursor)
                assertTrue("MediaStore row is missing for ${video.uri}", cursor!!.moveToFirst())
                assertEquals(0, cursor.getInt(0))
                assertTrue("published MediaStore row is empty", cursor.getLong(1) > 0L)
            }
            assertVideoPlayable(context, video)
            assertTrue(core.closeAndAwait(15_000L))
        } finally {
            withContext(Dispatchers.Main) { core.close() }
            saved?.let { deleteVideo(context, it) }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.Q)
    fun cameraXFinalizeLeavesMediaStorePendingUntilCorePublishes() = runBlocking {
        val context = targetContext()
        assumeCamera(context)
        val resolver = context.contentResolver
        val owner = SimpleLifecycleOwner()
        val provider = ProcessCameraProvider.getInstance(context).awaitValue(10_000L, "camera provider")
        val capture = VideoCapture.withOutput(Recorder.Builder().build())
        val gateway = CameraXVideoRecordingGateway(context, capture)
        val output = VideoOutputFactory.allocate(
            context, MediaDestination.Gallery("Movies/CameraCoreP0"), "p0-pending-${UUID.randomUUID()}.mp4",
        )
        val started = CompletableDeferred<Unit>()
        val finalized = CompletableDeferred<VideoRecordingEvent.Finalize>()
        var recording: VideoRecordingHandle? = null
        var uri = output.expectedUri
        fun pending(row: Uri): Int = requireNotNull(
            resolver.query(row, arrayOf(MediaStore.Video.Media.IS_PENDING), null, null, null),
        ).use { cursor ->
            assertTrue("missing MediaStore row", cursor.moveToFirst())
            cursor.getInt(0)
        }
        try {
            withContext(Dispatchers.Main) {
                owner.resume()
                provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, capture)
                recording = gateway.start(output.options, false, ContextCompat.getMainExecutor(context)) { event ->
                    if (event is VideoRecordingEvent.Status && event.durationMillis >= 500L) started.complete(Unit)
                    if (event is VideoRecordingEvent.Finalize) finalized.complete(event)
                }
            }
            withTimeout(30_000L) { started.await() }
            withContext(Dispatchers.Main) { recording?.stop() }
            val event = withTimeout(25_000L) { finalized.await() }
            uri = requireNotNull(output.expectedUri ?: event.outputUri)
            assertEquals(0, event.errorCode)
            assertEquals("CameraX must leave publication to the core", 1, pending(uri))
            assertTrue(MediaExtractorVideoOutputValidator(context).isPlayable(output, event.outputUri))
            output.finalize(true, event.outputUri)
            assertEquals(0, pending(uri))
        } finally {
            withContext(Dispatchers.Main) {
                recording?.close()
                provider.unbind(capture)
                owner.destroy()
            }
            output.finalize(false, uri)
        }
    }

    @Test
    fun rejectedPrivateRecordingHasDurableExplicitRecovery() = runBlocking {
        val context = targetContext()
        val displayName = "p0-rejected-${UUID.randomUUID()}.mp4"
        val file = File(context.filesDir, "camera-core/videos/$displayName")
        file.parentFile?.mkdirs()
        file.writeText("not an MP4")
        val output = AppPrivateOutput(file)
        assertFalse(MediaExtractorVideoOutputValidator(context).isPlayable(output, output.expectedUri))
        val location = output.quarantine(output.expectedUri)
        QuarantinedVideoStore(context).record(location, MediaDestination.AppPrivate, System.currentTimeMillis())
        val core = CameraCore(context)
        val id = location.displayName.substringBeforeLast('.')
        try {
            val recovered = core.listQuarantinedVideos().getOrThrow().singleOrNull { it.id == id }
            assertNotNull("a new core must recover the rejected location", recovered)
            assertEquals(location.file, recovered!!.file)
            assertFalse(location.file!!.name == displayName)
            assertFalse(hasPlayableVideoTrack(context, requireNotNull(recovered.uri)))
            assertTrue(core.deleteQuarantinedVideo(id).getOrThrow())
            assertFalse(location.file.exists())
            assertFalse(core.listQuarantinedVideos().getOrThrow().any { it.id == id })
        } finally {
            core.deleteQuarantinedVideo(id)
            file.delete()
            location.file?.delete()
            withContext(Dispatchers.Main) { core.close() }
        }
    }

    private fun assumeCamera(context: Context) {
        assumeTrue("a back camera is required", CameraCore.isSupported(context, CameraLens.BACK))
    }
}

internal fun assertVideoPlayable(context: Context, video: SavedVideo): MediaFormat {
    val format = videoTrackFormat(context, video.uri)
    assertTrue("no playable video track in ${video.uri}", format != null)
    return requireNotNull(format)
}

private fun hasPlayableVideoTrack(context: Context, uri: Uri): Boolean =
    videoTrackFormat(context, uri) != null

private fun videoTrackFormat(context: Context, uri: Uri): MediaFormat? {
    val extractor = MediaExtractor()
    return try {
        if (uri.scheme == ContentResolver.SCHEME_FILE) {
            extractor.setDataSource(requireNotNull(uri.path))
        } else {
            extractor.setDataSource(context, uri, null)
        }
        (0 until extractor.trackCount).firstNotNullOfOrNull { index ->
            extractor.getTrackFormat(index).takeIf { format ->
                format.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
        }
    } catch (error: Exception) {
        null
    } finally {
        extractor.release()
    }
}

internal fun deleteVideo(context: Context, video: SavedVideo): Boolean =
    if (video.uri.scheme == ContentResolver.SCHEME_FILE) {
        video.uri.path?.let { File(it).delete() } == true
    } else {
        context.contentResolver.delete(video.uri, null, null) > 0
    }
