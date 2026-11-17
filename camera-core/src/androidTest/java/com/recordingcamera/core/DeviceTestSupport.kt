package com.recordingcamera.core

import android.content.Context
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Dispatchers

internal fun deviceConfig(destination: MediaDestination = MediaDestination.AppPrivate) = CameraCoreConfig(
    photo = PhotoConfig(destination = destination, flashMode = FlashMode.OFF),
    video = VideoConfig(
        destination = destination,
        quality = VideoQuality.FHD,
        frameRate = 30,
        audioEnabled = false,
    ),
    rotationSource = RotationSource.Zero,
    openTimeoutMillis = 10_000,
)

internal suspend fun CameraCore.openForDeviceTest(config: CameraCoreConfig) {
    withContext(Dispatchers.Main) { open(config) }.getOrThrow()
}

internal suspend fun CameraCore.captureForDeviceTest(): SavedPhoto = coroutineScope {
    val result = async(start = CoroutineStart.UNDISPATCHED) {
        events.first { it is CameraCoreEvent.PhotoSaved || it is CameraCoreEvent.PhotoSaveFailed }
    }
    withContext(Dispatchers.Main) { capture() }.getOrThrow()
    when (val event = withTimeout(30_000) { result.await() }) {
        is CameraCoreEvent.PhotoSaved -> event.photo
        is CameraCoreEvent.PhotoSaveFailed -> throw AssertionError("photo save failed", event.error)
        else -> throw AssertionError("unexpected photo event $event")
    }
}

internal suspend fun CameraCore.recordForDeviceTest(
    durationMillis: Long = 250L,
    beforeStop: suspend () -> Unit = {},
): SavedVideo = coroutineScope {
    val result = async(start = CoroutineStart.UNDISPATCHED) {
        events.first { it is CameraCoreEvent.VideoSaved || it is CameraCoreEvent.VideoFailed }
    }
    withContext(Dispatchers.Main) { startRecording() }.getOrThrow()
    val started = withTimeout(30_000) {
        state.first { it.video is VideoState.Recording || it.video is VideoState.Idle }
    }
    if (started.video !is VideoState.Recording) {
        result.cancel()
        throw AssertionError("recording did not start", started.error)
    }
    withTimeout(durationMillis + 30_000L) {
        state.first { (it.video as? VideoState.Recording)?.elapsedMillis?.let { elapsed -> elapsed >= durationMillis } == true }
    }
    beforeStop()
    withContext(Dispatchers.Main) { stopRecording() }
    when (val event = withTimeout(35_000) { result.await() }) {
        is CameraCoreEvent.VideoSaved -> event.video
        is CameraCoreEvent.VideoFailed -> throw AssertionError("video finalization failed", event.error)
        else -> throw AssertionError("unexpected video event $event")
    }
}

internal fun descriptorCount(): Int = java.io.File("/proc/self/fd").list()?.size ?: -1

internal fun descriptorSummary(): String = java.io.File("/proc/self/fd").listFiles().orEmpty()
    .mapNotNull { file ->
        try {
            android.system.Os.readlink(file.absolutePath)
        } catch (_: Exception) {
            null
        }
    }
    .groupingBy(::descriptorGroup)
    .eachCount()
    .toSortedMap()
    .entries
    .joinToString { (target, count) -> "$target=$count" }

private fun descriptorGroup(target: String): String = when {
    target.startsWith("socket:[") -> "socket"
    target.startsWith("pipe:[") -> "pipe"
    target.startsWith("anon_inode:[") -> target.removePrefix("anon_inode:[").removeSuffix("]")
    target.startsWith("/dev/ashmem") -> "/dev/ashmem"
    target.startsWith("/memfd:") -> target.substringBefore(" (deleted)")
    else -> target
}

internal fun targetContext(): Context =
    androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
