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
            val openedDescriptors = descriptorCount()
            assertTrue("fd count is unavailable on this device", openedDescriptors >= 0)
            val deadline = SystemClock.elapsedRealtime() + durationMillis
            while (SystemClock.elapsedRealtime() < deadline) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                var activeMeasurement: DescriptorMeasurement? = null
                val video = core.recordForDeviceTest(
                    durationMillis = remaining.coerceAtMost(SEGMENT_MILLIS),
                    beforeStop = { activeMeasurement = measureDescriptorsWhenSettled() },
                )
                pendingCleanup = video
                val format = assertVideoPlayable(context, video)
                val measurement = requireNotNull(activeMeasurement)
                val descriptors = measurement.count
                assertTrue("active fd count did not settle; window=${measurement.samples}", measurement.settled)
                if (baselineDescriptors < 0) {
                    baselineDescriptors = descriptors
                    Log.i(TAG, "baseline active fds=$descriptors, targets=${descriptorSummary()}")
                } else {
                    if (descriptors > baselineDescriptors + MAX_DESCRIPTOR_GROWTH) {
                        Log.e(
                            TAG,
                            "active fd threshold exceeded: $baselineDescriptors -> $descriptors, " +
                                "targets=${descriptorSummary()}",
                        )
                    }
                    assertTrue(
                        "active fd count grew from $baselineDescriptors to $descriptors; samples=$descriptorCounts",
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
                        "size=${width}x$height, fps=$frameRate, activeFds=$descriptors, " +
                        "fdWindow=${measurement.samples}",
                )
            }
            assertTrue("no recording segment completed", completedSegments > 0)
            assertTrue(core.closeAndAwait(15_000L))
            val maximumClosedDescriptors = openedDescriptors + MAX_DESCRIPTOR_GROWTH
            val closedMeasurement = measureDescriptorsWhenSettled(maximumClosedDescriptors)
            Log.i(
                TAG,
                "closed fds=${closedMeasurement.count}, opened=$openedDescriptors, " +
                    "targets=${descriptorSummary()}",
            )
            assertTrue(
                "fd count did not return to $maximumClosedDescriptors within " +
                    "$DESCRIPTOR_SETTLE_TIMEOUT_MILLIS ms after close; " +
                    "count=${closedMeasurement.count}, window=${closedMeasurement.samples}",
                closedMeasurement.settled,
            )
        } finally {
            withContext(Dispatchers.Main) { core.close() }
            pendingCleanup?.let { deleteVideo(context, it) }
        }
    }

    private data class DescriptorMeasurement(
        val count: Int,
        val samples: List<Int>,
        val settled: Boolean,
    )

    private suspend fun measureDescriptorsWhenSettled(
        maximumCount: Int = Int.MAX_VALUE,
    ): DescriptorMeasurement {
        val deadline = SystemClock.elapsedRealtime() + DESCRIPTOR_SETTLE_TIMEOUT_MILLIS
        val samples = mutableListOf<Int>()
        var windowMin = Int.MAX_VALUE
        var windowMax = Int.MIN_VALUE
        var stableSince = SystemClock.elapsedRealtime()
        var descriptors = -1
        while (SystemClock.elapsedRealtime() < deadline) {
            val now = SystemClock.elapsedRealtime()
            descriptors = descriptorCount()
            samples += descriptors
            if (maxOf(windowMax, descriptors) - minOf(windowMin, descriptors) > DESCRIPTOR_WINDOW_JITTER) {
                windowMin = descriptors
                windowMax = descriptors
                stableSince = now
            }
            if (descriptors >= 0 &&
                now - stableSince >= DESCRIPTOR_STABLE_WINDOW_MILLIS &&
                descriptors <= maximumCount
            ) {
                return DescriptorMeasurement(descriptors, samples, settled = true)
            }
            kotlinx.coroutines.delay(DESCRIPTOR_SAMPLE_INTERVAL_MILLIS)
        }
        return DescriptorMeasurement(descriptorCount(), samples, settled = false)
    }

    private companion object {
        const val SEGMENT_MILLIS = 30_000L
        const val MAX_DESCRIPTOR_GROWTH = 32
        const val DESCRIPTOR_SETTLE_TIMEOUT_MILLIS = 10_000L
        const val DESCRIPTOR_STABLE_WINDOW_MILLIS = 1_000L
        const val DESCRIPTOR_SAMPLE_INTERVAL_MILLIS = 100L
        const val DESCRIPTOR_WINDOW_JITTER = 2
        const val TAG = "CameraCoreP0Soak"
    }
}
