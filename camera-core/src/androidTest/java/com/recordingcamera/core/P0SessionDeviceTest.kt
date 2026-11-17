package com.recordingcamera.core

import android.Manifest
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class P0SessionDeviceTest {
    @get:Rule
    val cameraPermission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    @Test
    fun concurrentOpenAndLensSwitchRemainSerialized() = runBlocking {
        val context = targetContext()
        assumeTrue("back and front cameras are required", CameraCore.isSupported(context, CameraLens.BACK) &&
            CameraCore.isSupported(context, CameraLens.FRONT))
        val config = deviceConfig()
        val core = CameraCore(context)
        try {
            val opening = async(Dispatchers.Main) { core.open(config) }
            val switching = async(Dispatchers.Main) { core.switchLens(CameraLens.FRONT) }
            val restoring = async(Dispatchers.Main) { core.open(config) }
            val outcomes = withTimeout(60_000L) { awaitAll(opening, switching, restoring) }
            outcomes.forEachIndexed { index, outcome ->
                assertTrue("session operation $index failed: ${outcome.exceptionOrNull()}", outcome.isSuccess)
            }
            assertEquals(CameraStatus.READY, core.state.value.status)
            assertEquals(CameraLens.BACK, core.state.value.lens)
            assertTrue(core.closeAndAwait(15_000L))
        } finally {
            withContext(Dispatchers.Main) { core.close() }
        }
    }

    @Test
    fun closeDuringOpenIsNonBlockingAndRejectsLateWork() = runBlocking {
        val context = targetContext()
        assumeTrue("a back camera is required", CameraCore.isSupported(context, CameraLens.BACK))
        val config = deviceConfig()
        val core = CameraCore(context)
        var closeDurationMillis = -1L
        val pendingOpen = withContext(Dispatchers.Main) {
            val operation = async { core.open(config) }
            yield()
            assertEquals(CameraStatus.OPENING, core.state.value.status)
            val startedAt = SystemClock.elapsedRealtime()
            core.close()
            closeDurationMillis = SystemClock.elapsedRealtime() - startedAt
            operation
        }
        try {
            val outcome = withTimeout(20_000L) { pendingOpen.await() }
            assertTrue(
                "in-flight open returned ${outcome.exceptionOrNull()}",
                outcome.exceptionOrNull() is CameraError.SessionClosed,
            )
            assertEquals(CameraStatus.CLOSED, core.state.value.status)
            assertTrue("synchronous close blocked for $closeDurationMillis ms", closeDurationMillis < 1_000L)
            assertTrue(core.closeAndAwait(15_000L))
            val reopened = withContext(Dispatchers.Main) { core.open(config) }
            assertTrue(reopened.exceptionOrNull() is CameraError.SessionClosed)
            assertEquals(CameraStatus.CLOSED, core.state.value.status)
        } finally {
            withContext(Dispatchers.Main) { core.close() }
        }
    }

    @Test
    fun rejectedRebindKeepsActiveRecordingPlayable() = runBlocking {
        val context = targetContext()
        assumeTrue("a back camera is required", CameraCore.isSupported(context, CameraLens.BACK))
        val config = deviceConfig()
        val core = CameraCore(context)
        var saved: SavedVideo? = null
        try {
            core.openForDeviceTest(config)
            saved = core.recordForDeviceTest(
                durationMillis = 2_000L,
                beforeStop = {
                    val outcome = withContext(Dispatchers.Main) {
                        core.updateConfig(config.copy(video = config.video.copy(bitRate = 8_000_000)))
                    }
                    assertTrue(
                        "active recording accepted a rebinding config: $outcome",
                        outcome.exceptionOrNull() is CameraError.InvalidState,
                    )
                    assertTrue(core.state.value.video is VideoState.Recording)
                },
            )
            assertVideoPlayable(context, requireNotNull(saved))
            assertTrue(core.closeAndAwait(15_000L))
        } finally {
            withContext(Dispatchers.Main) { core.close() }
            saved?.let { deleteVideo(context, it) }
        }
    }
}
