package com.recordingcamera.core

import android.Manifest
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class P0CameraInterruptionDeviceTest {
    @get:Rule
    val cameraPermission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    @Test
    fun competingCameraDisconnectsAndReleaseRecoversSameCore() = runBlocking {
        val context = targetContext()
        assumeTrue("a back camera is required", CameraCore.isSupported(context, CameraLens.BACK))
        val manager = context.getSystemService(CameraManager::class.java)
        val cameraId = manager.backCameraId()
        assumeTrue("a Camera2 back camera is required", cameraId != null)
        val core = CameraCore(context)
        var competing: CompetingCamera? = null
        var saved: SavedVideo? = null
        try {
            core.openForDeviceTest(deviceConfig())
            val sessionFailure = async(start = CoroutineStart.UNDISPATCHED) {
                core.events.first { it is CameraCoreEvent.SessionFailed } as CameraCoreEvent.SessionFailed
            }
            competing = CompetingCamera(manager, requireNotNull(cameraId)).also { it.open() }

            val interrupted = withTimeout(15_000L) {
                core.state.first { it.status == CameraStatus.INTERRUPTED }
            }
            assertTrue(
                "unexpected camera interruption: ${interrupted.error}",
                interrupted.error is CameraError.InUse || interrupted.error is CameraError.Disconnected,
            )
            val failure = withTimeout(5_000L) { sessionFailure.await() }
            assertSame(interrupted.error, failure.error)
            assertEquals(CameraLens.BACK, interrupted.lens)

            competing?.close()
            competing = null
            withTimeout(30_000L) {
                core.state.first { it.status == CameraStatus.READY && it.error == null }
            }

            saved = core.recordForDeviceTest(durationMillis = 2_000L)
            assertVideoPlayable(context, requireNotNull(saved))
            assertTrue(core.closeAndAwait(15_000L))
        } finally {
            competing?.close()
            withContext(Dispatchers.Main) { core.close() }
            saved?.let { deleteVideo(context, it) }
        }
    }

    private fun CameraManager.backCameraId(): String? = cameraIdList.firstOrNull { id ->
        getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
            CameraCharacteristics.LENS_FACING_BACK
    }

    private class CompetingCamera(
        private val manager: CameraManager,
        private val cameraId: String,
    ) {
        private val lock = Any()
        private val opened = CompletableDeferred<CameraDevice>()
        private var device: CameraDevice? = null
        private var closed = false

        @Suppress("MissingPermission")
        suspend fun open(): CameraDevice {
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        val shouldClose = synchronized(lock) {
                            if (closed) {
                                true
                            } else {
                                device = camera
                                false
                            }
                        }
                        if (shouldClose) camera.close()
                        opened.complete(camera)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        opened.completeExceptionally(CameraAccessException(CameraAccessException.CAMERA_DISCONNECTED))
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        opened.completeExceptionally(IllegalStateException("competing camera error $error"))
                    }
                },
                Handler(Looper.getMainLooper()),
            )
            return withTimeout(10_000L) { opened.await() }
        }

        fun close() {
            val current = synchronized(lock) {
                closed = true
                device.also { device = null }
            }
            current?.close()
        }
    }
}
