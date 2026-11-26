package com.recordingcamera.core

import android.Manifest
import android.os.SystemClock
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.recordingcamera.core.util.SimpleLifecycleOwner
import com.recordingcamera.core.util.awaitValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun cancellingOpenDiscardsItsBindingAndAllowsReopen() = runBlocking {
        val context = targetContext()
        assumeTrue(CameraCore.isSupported(context, CameraLens.BACK))
        val core = CameraCore(context)
        try {
            val opening = async(Dispatchers.Main) {
                val openingJob = currentCoroutineContext().job
                core.open(deviceConfig().copy(rotationSource = RotationSource {
                    openingJob.cancel()
                    Surface.ROTATION_0
                }))
            }
            withTimeout(20_000L) { opening.join() }
            assertTrue(opening.isCancelled)
            assertEquals(CameraStatus.IDLE, core.state.value.status)
            assertTrue(core.state.value.availableUseCases.isEmpty())
            core.openForDeviceTest(deviceConfig())
            assertEquals(CameraStatus.READY, core.state.value.status)
        } finally {
            core.closeAndAwait(15_000L)
        }
    }

    @Test
    fun rebindAndClosePreserveHostCameraXUseCase() = runBlocking {
        val context = targetContext()
        assumeTrue(CameraCore.isSupported(context, CameraLens.BACK))
        val core = CameraCore(context)
        val provider = ProcessCameraProvider.getInstance(context).awaitValue(10_000, "host camera provider")
        val host = SimpleLifecycleOwner()
        val preview = Preview.Builder().build()
        try {
            val config = deviceConfig()
            core.openForDeviceTest(config)
            withContext(Dispatchers.Main) {
                provider.bindToLifecycle(host, CameraSelector.DEFAULT_BACK_CAMERA, preview)
                assertTrue(provider.isBound(preview))
            }
            core.openForDeviceTest(config)
            withContext(Dispatchers.Main) { assertTrue("rebind detached the host preview", provider.isBound(preview)) }

            assertTrue(core.closeAndAwait(15_000L))
            withContext(Dispatchers.Main) { assertTrue("close detached the host preview", provider.isBound(preview)) }
        } finally {
            core.closeAndAwait(15_000L)
            withContext(Dispatchers.Main) {
                provider.unbind(preview)
                host.destroy()
            }
        }
    }

    @Test
    fun synchronousCloseStartsSharedFinalizationAndSavesRecording() = runBlocking {
        val context = targetContext()
        assumeTrue(CameraCore.isSupported(context, CameraLens.BACK))
        val core = CameraCore(context)
        val existing = core.listQuarantinedVideos().getOrThrow().map { it.id }.toSet()
        try {
            core.openForDeviceTest(deviceConfig())
            withContext(Dispatchers.Main) { core.startRecording().getOrThrow() }
            withTimeout(30_000L) {
                core.state.first { (it.video as? VideoState.Recording)?.elapsedMillis?.let { ms -> ms >= 750L } == true }
            }
            withContext(Dispatchers.Main) {
                core.close()
                assertEquals(CameraStatus.CLOSED, core.state.value.status)
                core.close()
            }
            assertTrue(core.closeAndAwait(20_000L))
            val saved = requireNotNull(core.state.value.lastVideo) { "close discarded the accepted recording" }
            assertVideoPlayable(context, saved)
            assertNull(core.state.value.error)
        } finally {
            core.closeAndAwait(20_000L)
            core.state.value.lastVideo?.let { deleteVideo(context, it) }
            core.listQuarantinedVideos().getOrThrow().filter { it.id !in existing }.forEach {
                core.deleteQuarantinedVideo(it.id).getOrThrow()
            }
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
