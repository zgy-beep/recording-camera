package com.recordingcamera.core.testing

import com.recordingcamera.core.CameraCoreEvent
import com.recordingcamera.core.CameraCoreState
import com.recordingcamera.core.internal.CoreStateSink
import com.recordingcamera.core.internal.projectEvent

internal class FakeCoreStateSink : CoreStateSink {
    var state = CameraCoreState()
        private set
    val events = mutableListOf<CameraCoreEvent>()

    override fun current(): CameraCoreState = state

    override fun update(transform: (CameraCoreState) -> CameraCoreState) {
        state = transform(state)
    }

    override fun emit(event: CameraCoreEvent) {
        state = state.projectEvent(event)
        events += event
    }
}
