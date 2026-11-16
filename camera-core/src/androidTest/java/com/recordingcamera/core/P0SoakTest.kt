package com.recordingcamera.core

import android.Manifest
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class P0SoakTest {
    @get:Rule
    val cameraPermission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    @Test
    fun explicitlyRequestedRecordingSoakKeepsOutputsPlayableAndFdsBounded() = runBlocking {
        val seconds = InstrumentationRegistry.getArguments().getString("soakSeconds")?.toLongOrNull()
        assumeTrue("soak is opt-in; pass an explicit positive soakSeconds argument", seconds != null && seconds > 0L)
        val durationMillis = Math.multiplyExact(seconds!!, 1_000L)
        val context = targetContext()
        assumeTrue("a back camera is required", CameraCore.isSupported(context, CameraLens.BACK))
        val core = CameraCore(context)
        val descriptorCounts = mutableListOf<Int>()
        var pendingCleanup: SavedVideo? = null
        var baselineDescriptors = -1
        var completedSegments = 0
        try {
            core.openForDeviceTest(deviceConfig())
            val deadline = SystemClock.elapsedRealtime() + durationMillis
            while (SystemClock.elapsedRealtime() < deadline) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                val video = core.recordForDeviceTest(durationMillis = remaining.coerceAtMost(SEGMENT_MILLIS))
                pendingCleanup = video
                val format = assertVideoPlayable(context, video)
                val descriptors = descriptorCount()
                assertTrue("fd count is unavailable on this device", descriptors >= 0)
                if (baselineDescriptors < 0) {
                    baselineDescriptors = descriptors
                } else {
                    assertTrue(
                        "fd count grew from $baselineDescriptors to $descriptors; samples=$descriptorCounts",
                        descriptors <= baselineDescriptors + MAX_DESCRIPTOR_GROWTH,
                    )
                }
                descriptorCounts += descriptors
                assertTrue("failed to clean up completed segment ${video.uri}", deleteVideo(context, video))
                pendingCleanup = null
                completedSegments++
                val width = format.getInteger(android.media.MediaFormat.KEY_WIDTH)
                val height = format.getInteger(android.media.MediaFormat.KEY_HEIGHT)
                val frameRate = if (format.containsKey(android.media.MediaFormat.KEY_FRAME_RATE)) {
                    format.getInteger(android.media.MediaFormat.KEY_FRAME_RATE).toString()
                } else {
                    "unknown"
                }
                Log.i(
                    TAG,
                    "completed=$completedSegments, bytes=${video.sizeBytes}, " +
                        "size=${width}x$height, fps=$frameRate, fds=$descriptors",
                )
            }
            assertTrue("no recording segment completed", completedSegments > 0)
            assertTrue(core.closeAndAwait(15_000L))
        } finally {
            withContext(Dispatchers.Main) { core.close() }
            pendingCleanup?.let { deleteVideo(context, it) }
        }
    }

    private companion object {
        const val SEGMENT_MILLIS = 30_000L
        const val MAX_DESCRIPTOR_GROWTH = 32
        const val TAG = "CameraCoreP0Soak"
    }
}
