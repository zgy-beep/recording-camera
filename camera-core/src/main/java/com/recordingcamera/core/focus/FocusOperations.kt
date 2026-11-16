package com.recordingcamera.core.focus

import androidx.camera.core.CameraControl
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.MeteringPointFactory
import com.recordingcamera.core.util.onResult
import java.util.concurrent.TimeUnit

internal interface FocusOperations {
    fun cancel()

    fun start(
        factory: MeteringPointFactory,
        x: Float,
        y: Float,
        size: Float,
        autoCancelMillis: Long,
        onResult: (Boolean) -> Unit,
    )
}

internal class CameraXFocusOperations(private val control: CameraControl) : FocusOperations {
    override fun cancel() {
        control.cancelFocusAndMetering().onResult({}, {})
    }

    override fun start(
        factory: MeteringPointFactory,
        x: Float,
        y: Float,
        size: Float,
        autoCancelMillis: Long,
        onResult: (Boolean) -> Unit,
    ) {
        val action = FocusMeteringAction.Builder(
            factory.createPoint(x, y, size),
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE,
        ).setAutoCancelDuration(autoCancelMillis, TimeUnit.MILLISECONDS).build()
        control.startFocusAndMetering(action).onResult(
            { onResult(it.isFocusSuccessful) },
            { onResult(false) },
        )
    }
}
