package com.recordingcamera.core

import android.Manifest
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class P0CaptureRebindTest {
    @get:Rule
    val cameraPermission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    @Test
    fun fiftyAcceptedCapturesSurviveTenRebindsWithoutDuplicateOutputs() = runBlocking {
        val context = targetContext()
        assumeTrue("a back camera is required", CameraCore.isSupported(context, CameraLens.BACK))
        val config = deviceConfig().copy(
            photo = deviceConfig().photo.copy(maxPendingCaptures = CAPTURE_GROUP + 1),
        )
        val core = CameraCore(context)
        val savedPhotos = mutableListOf<SavedPhoto>()
        try {
            core.openForDeviceTest(config)
            repeat(CAPTURE_COUNT / CAPTURE_GROUP) {
                savedPhotos += captureGroupThenRebind(core, config)
            }
            assertEquals(CAPTURE_COUNT, savedPhotos.size)
            assertEquals(CAPTURE_COUNT, savedPhotos.map { it.displayName }.toSet().size)
            assertEquals(CAPTURE_COUNT, savedPhotos.map { captureId(it) }.toSet().size)
            assertEquals(0, core.pendingPhotos)
            savedPhotos.forEach { photo ->
                val file = requireNotNull(photo.file)
                assertTrue("published file is missing: $file", file.isFile)
                assertEquals(file.length(), photo.sizeBytes)
                assertTrue(photo.width > 0 && photo.height > 0)
                assertFalse(pendingFile(context, photo).exists())
            }
            assertTrue(core.closeAndAwait(30_000L))
        } finally {
            withContext(Dispatchers.Main) { core.close() }
            savedPhotos.forEach { photo -> photo.file?.delete() }
        }
    }

    @Test
    fun acceptedCaptureIsSavedBeforeOrderlyCloseReturns() = runBlocking {
        val context = targetContext()
        assumeTrue("a back camera is required", CameraCore.isSupported(context, CameraLens.BACK))
        val core = CameraCore(context)
        var saved: SavedPhoto? = null
        val outcome = async(start = CoroutineStart.UNDISPATCHED) {
            core.events.first { it is CameraCoreEvent.PhotoSaved || it is CameraCoreEvent.PhotoSaveFailed }
        }
        try {
            core.openForDeviceTest(deviceConfig())
            withContext(Dispatchers.Main) { core.capture() }.getOrThrow()
            val closed = core.closeAndAwait(30_000L)
            val photo = when (val event = withTimeout(30_000L) { outcome.await() }) {
                is CameraCoreEvent.PhotoSaved -> event.photo
                is CameraCoreEvent.PhotoSaveFailed ->
                    throw AssertionError("capture save failed during orderly close", event.error)
                else -> throw AssertionError("unexpected capture event $event")
            }
            saved = photo
            assertTrue("orderly close returned before capture and saving completed", closed)
            assertEquals(0, core.pendingPhotos)
            val file = requireNotNull(photo.file)
            assertTrue("published file is missing: $file", file.isFile && file.length() > 0L)
            assertEquals(file.length(), photo.sizeBytes)
            assertFalse(pendingFile(context, photo).exists())
        } finally {
            outcome.cancel()
            withContext(Dispatchers.Main) { core.close() }
            saved?.file?.delete()
        }
    }

    private suspend fun captureGroupThenRebind(
        core: CameraCore,
        config: CameraCoreConfig,
    ): List<SavedPhoto> = coroutineScope {
        val outcomes = async(start = CoroutineStart.UNDISPATCHED) {
            core.events
                .filter { it is CameraCoreEvent.PhotoSaved || it is CameraCoreEvent.PhotoSaveFailed }
                .take(CAPTURE_GROUP)
                .toList()
        }
        try {
            repeat(CAPTURE_GROUP) {
                withContext(Dispatchers.Main) { core.capture() }.getOrThrow()
            }
            core.openForDeviceTest(config)
            withTimeout(120_000L) { outcomes.await() }.map { event ->
                when (event) {
                    is CameraCoreEvent.PhotoSaved -> event.photo
                    is CameraCoreEvent.PhotoSaveFailed ->
                        throw AssertionError("capture save failed across rebind: ${event.displayName}", event.error)
                    else -> throw AssertionError("unexpected capture event $event")
                }
            }
        } finally {
            outcomes.cancel()
        }
    }

    private fun captureId(photo: SavedPhoto): UUID =
        UUID.fromString(photo.displayName.substringAfterLast('_').substringBeforeLast('.'))

    private fun pendingFile(context: android.content.Context, photo: SavedPhoto): File =
        File(context.noBackupFilesDir, "camera-core/pending/${photo.displayName}.part")

    private companion object {
        const val CAPTURE_COUNT = 50
        const val CAPTURE_GROUP = 5
    }
}
