package com.recordingcamera.core.video

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.camera.video.FileDescriptorOutputOptions
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.OutputOptions
import androidx.camera.video.PendingRecording
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import java.util.concurrent.Executor

internal interface VideoRecordingGateway {
    fun start(
        options: OutputOptions,
        audioEnabled: Boolean,
        executor: Executor,
        onEvent: (VideoRecordingEvent) -> Unit,
    ): VideoRecordingHandle
}

internal interface VideoRecordingHandle {
    fun stop()
    fun pause()
    fun resume()
    fun close()
}

internal sealed interface VideoRecordingEvent {
    data object Start : VideoRecordingEvent
    data class Status(val durationMillis: Long, val bytesRecorded: Long) : VideoRecordingEvent
    data object Pause : VideoRecordingEvent
    data object Resume : VideoRecordingEvent
    data class Finalize(
        val errorCode: Int = VideoRecordEvent.Finalize.ERROR_NONE,
        val cause: Throwable? = null,
        val outputUri: Uri? = null,
        val durationMillis: Long = 0L,
        val bytesRecorded: Long = 0L,
    ) : VideoRecordingEvent
}

internal class CameraXVideoRecordingGateway(
    private val context: Context,
    private val videoCapture: VideoCapture<Recorder>,
) : VideoRecordingGateway {
    override fun start(
        options: OutputOptions,
        audioEnabled: Boolean,
        executor: Executor,
        onEvent: (VideoRecordingEvent) -> Unit,
    ): VideoRecordingHandle {
        var pending = prepare(options)
            ?: throw com.recordingcamera.core.CameraError.Unsupported(
                "unsupported video output options: ${options.javaClass.simpleName}",
            )
        if (audioEnabled) {
            val audioPermission = androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO,
            )
            if (audioPermission != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("permission ${Manifest.permission.RECORD_AUDIO} is not granted")
            }
            pending = pending.withAudioEnabled()
        }
        val recording = pending.start(executor) { event ->
            event.toInternalEvent()?.let(onEvent)
        }
        return CameraXVideoRecordingHandle(recording)
    }

    private fun prepare(options: OutputOptions): PendingRecording? = when {
        options is MediaStoreOutputOptions -> videoCapture.output.prepareRecording(context, options)
        options is FileDescriptorOutputOptions && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ->
            videoCapture.output.prepareRecording(context, options)
        options is FileOutputOptions -> videoCapture.output.prepareRecording(context, options)
        else -> null
    }

    private fun VideoRecordEvent.toInternalEvent(): VideoRecordingEvent? = when (this) {
        is VideoRecordEvent.Start -> VideoRecordingEvent.Start
        is VideoRecordEvent.Status -> VideoRecordingEvent.Status(
            durationMillis = recordingStats.recordedDurationNanos / 1_000_000L,
            bytesRecorded = recordingStats.numBytesRecorded,
        )
        is VideoRecordEvent.Pause -> VideoRecordingEvent.Pause
        is VideoRecordEvent.Resume -> VideoRecordingEvent.Resume
        is VideoRecordEvent.Finalize -> VideoRecordingEvent.Finalize(
            errorCode = error,
            cause = cause,
            outputUri = outputResults.outputUri,
            durationMillis = recordingStats.recordedDurationNanos / 1_000_000L,
            bytesRecorded = recordingStats.numBytesRecorded,
        )
        else -> null
    }
}

private class CameraXVideoRecordingHandle(
    private val recording: Recording,
) : VideoRecordingHandle {
    override fun stop() = recording.stop()
    override fun pause() = recording.pause()
    override fun resume() = recording.resume()
    override fun close() = recording.close()
}
