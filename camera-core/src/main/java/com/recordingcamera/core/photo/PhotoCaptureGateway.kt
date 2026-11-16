package com.recordingcamera.core.photo

import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import com.recordingcamera.core.CameraError
import java.io.File
import java.util.concurrent.Executor

internal interface PhotoCaptureGateway {
    fun takePicture(
        file: File,
        rotation: Int,
        mirrorHorizontally: Boolean,
        executor: Executor,
        onComplete: (CameraError?) -> Unit,
    )
}

internal class CameraXPhotoCaptureGateway(
    private val imageCapture: ImageCapture,
) : PhotoCaptureGateway {
    override fun takePicture(
        file: File,
        rotation: Int,
        mirrorHorizontally: Boolean,
        executor: Executor,
        onComplete: (CameraError?) -> Unit,
    ) {
        imageCapture.targetRotation = rotation
        val metadata = ImageCapture.Metadata().apply {
            isReversedHorizontal = mirrorHorizontally
        }
        val options = ImageCapture.OutputFileOptions.Builder(file)
            .setMetadata(metadata)
            .build()
        imageCapture.takePicture(
            options,
            executor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    onComplete(null)
                }

                override fun onError(exception: ImageCaptureException) {
                    onComplete(CameraError.CaptureFailed(exception))
                }
            },
        )
    }
}
