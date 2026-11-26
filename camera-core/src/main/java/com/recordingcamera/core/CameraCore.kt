package com.recordingcamera.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCaptureSession
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.MeteringPointFactory
import androidx.camera.core.Preview.SurfaceProvider
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import com.recordingcamera.core.internal.CameraBinder
import com.recordingcamera.core.internal.CameraCapabilitiesReader
import com.recordingcamera.core.internal.CameraRecoveryPolicy
import com.recordingcamera.core.internal.CameraSessionGate
import com.recordingcamera.core.internal.CameraStateMonitor
import com.recordingcamera.core.internal.CaptureProfile
import com.recordingcamera.core.internal.CaptureProfileFactory
import com.recordingcamera.core.internal.ConfigDiff
import com.recordingcamera.core.internal.CoreStateSink
import com.recordingcamera.core.internal.ExtensionsResolver
import com.recordingcamera.core.internal.createCoreEventFlow
import com.recordingcamera.core.internal.projectEvent
import com.recordingcamera.core.internal.toSnapshot
import com.recordingcamera.core.focus.FocusController
import com.recordingcamera.core.photo.CameraXPhotoCaptureGateway
import com.recordingcamera.core.photo.PhotoCaptureController
import com.recordingcamera.core.photo.PhotoSaveQueue
import com.recordingcamera.core.storage.PendingPhotoJournal
import com.recordingcamera.core.storage.QuarantinedVideoStore
import com.recordingcamera.core.storage.SinkPhotoSaveStore
import com.recordingcamera.core.storage.pendingCaptureDirectory
import com.recordingcamera.core.storage.toSavedPhoto
import com.recordingcamera.core.util.SimpleLifecycleOwner
import com.recordingcamera.core.util.WindowManagerRotationSource
import com.recordingcamera.core.util.awaitValue
import com.recordingcamera.core.video.CameraXVideoRecordingGateway
import com.recordingcamera.core.video.MediaExtractorVideoOutputValidator
import com.recordingcamera.core.video.StorageErrorPolicy
import com.recordingcamera.core.video.VideoOutputFactory
import com.recordingcamera.core.video.VideoRecordingController
import com.recordingcamera.core.video.VideoStabilizationPolicy
import com.recordingcamera.core.zoom.ZoomController
import com.recordingcamera.core.zoom.ZoomMath
import java.io.File
import java.util.concurrent.Executor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The camera session: one CameraX binding, one zoom/focus/torch owner, one ordered event stream.
 *
 * Typical use:
 * ```
 * val core = CameraCore(context)
 * core.setPreviewSurfaceProvider(previewView.surfaceProvider)
 * core.setMeteringPointFactory(previewView.meteringPointFactory)
 * core.open(CameraCoreConfig(lens = CameraLens.BACK))
 * core.state.collect { /* render */ }
 * core.capture()
 * ```
 *
 * Threading: every public method is safe to call from the main thread. `open`, `switchLens`,
 * `updateConfig`, `focusAt` and `closeAndAwait` are suspending; other operations start work and
 * report through [state] and [events].
 * The class owns a main-immediate coroutine scope that survives rebinds, so collectors do not have
 * to re-subscribe when the lens or the use case set changes.
 */
class CameraCore(
    context: Context,
    initialConfig: CameraCoreConfig = CameraCoreConfig(),
) : AutoCloseable {

    private val appContext: Context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainExecutor: Executor = ContextCompat.getMainExecutor(appContext)
    private val lifecycleOwner = SimpleLifecycleOwner()
    private val binder = CameraBinder(appContext)

    private val _state = MutableStateFlow(CameraCoreState())

    /** Latest process-local state; artifact fields are not a durable media history. */
    val state: StateFlow<CameraCoreState> = _state.asStateFlow()

    private val _events = createCoreEventFlow()

    /**
     * Best-effort immediate notifications with no replay and a bounded drop-oldest buffer.
     * Successful artifacts are persisted before notification. Hosts needing a complete history must
     * maintain their own index or query the destination instead of relying on event delivery.
     */
    val events: SharedFlow<CameraCoreEvent> = _events.asSharedFlow()

    private val stateSink = object : CoreStateSink {
        override fun current(): CameraCoreState = _state.value
        override fun update(transform: (CameraCoreState) -> CameraCoreState) {
            _state.update(transform)
        }

        override fun emit(event: CameraCoreEvent) {
            _state.update { current -> current.projectEvent(event) }
            _events.tryEmit(event)
        }
    }

    private val sessionGate = CameraSessionGate()
    private val cameraStateMonitor = CameraStateMonitor(stateSink, ::onSessionInterrupted)

    /** Configuration of the current (or next) session. */
    var config: CameraCoreConfig = initialConfig
        private set

    private var provider: ProcessCameraProvider? = null
    private var session: CameraBinder.BoundSession? = null
    private var observedCameraState: LiveData<CameraState>? = null
    private var cameraStateObserver: Observer<CameraState>? = null
    private var recoveryJob: Job? = null
    private var recoveryAttempts = 0
    private var zoom: ZoomController? = null
    private var focus: FocusController? = null
    private var photo: PhotoCaptureController? = null
    private var video: VideoRecordingController? = null
    private var decision: VideoStabilizationPolicy.Decision =
        VideoStabilizationPolicy.Decision(false, initialConfig.video.quality, initialConfig.video.frameRate)

    private val photoSaves = PhotoSaveQueue(
        journal = PendingPhotoJournal.create(appContext),
        pendingDirectory = pendingCaptureDirectory(appContext),
        legacyJournalFile = File(appContext.filesDir, "camera-core/pending_photos.tsv"),
        legacyPendingDirectory = File(appContext.filesDir, "camera-core/pending"),
        legacyDestination = { config.photo.destination },
        storage = SinkPhotoSaveStore(appContext),
        scope = scope,
        onEvent = { event ->
            when (event) {
                is PhotoSaveQueue.Event.Saved -> {
                    val saved = event.photo.toSavedPhoto(event.lens, event.capturedAtMillis)
                    stateSink.emit(
                        if (event.recovered) {
                            CameraCoreEvent.RecoveredPhoto(saved)
                        } else {
                            CameraCoreEvent.PhotoSaved(saved)
                        },
                    )
                }
                is PhotoSaveQueue.Event.Failed ->
                    stateSink.emit(CameraCoreEvent.PhotoSaveFailed(event.displayName, event.error))
            }
        },
        onState = { pending, queued ->
            _state.update { current ->
                current.copy(
                    photo = if (pending > 0 || queued > 0) {
                        PhotoState.Busy(pending = pending, queued = queued)
                    } else {
                        PhotoState.Idle
                    },
                )
            }
        },
    )

    private val quarantinedVideoStore = QuarantinedVideoStore(appContext)

    private var activeRotationSource: RotationSource = RotationSource.Zero
    private var surfaceProvider: SurfaceProvider? = null
    private var meteringPointFactory: MeteringPointFactory? = null
    private var closed = false

    // ------------------------------------------------------------------------------------ session

    /**
     * Opens (or re-opens) the session and returns success only after the current camera is really OPEN.
     * Failures are returned instead of thrown so callers can decide whether to retry or degrade.
     * Coroutine cancellation is propagated; closing the core invalidates an in-flight open.
     */
    @JvmName("open")
    suspend fun open(config: CameraCoreConfig = this.config): Result<Unit> =
        runUserSessionOperation { openInternal(config) }

    /** Switches to the other physical camera and rebinds; zoom is preserved and clamped. */
    @JvmName("switchLens")
    suspend fun switchLens(lens: CameraLens): Result<Unit> = runUserSessionOperation {
        if (lens == config.lens && state.value.status == CameraStatus.READY) {
            Result.success(Unit)
        } else {
            openInternal(config.copy(lens = lens))
        }
    }

    /**
     * Applies a new configuration, rebinding only when the request actually needs it.
     *
     * Session operations are serialized. While a recording is in progress a rebind is refused with
     * [CameraError.InvalidState] instead of killing the file.
     */
    @JvmName("updateConfig")
    suspend fun updateConfig(config: CameraCoreConfig): Result<Unit> = runUserSessionOperation {
        if (ConfigDiff.requiresRebind(this.config, config)) {
            if (video?.isActive == true) {
                return@runUserSessionOperation Result.failure(
                    CameraError.InvalidState("stop the active recording before changing the bound profile"),
                )
            }
            return@runUserSessionOperation openInternal(config)
        }
        applyLiveConfig(config)
        Result.success(Unit)
    }

    private fun applyLiveConfig(config: CameraCoreConfig) {
        val previousConfig = this.config
        this.config = config
        // An extension pipeline owns its own flash decision; respect it while the extension is on.
        val extensionActive = state.value.activeExtension != null
        session?.imageCapture?.flashMode =
            if (extensionActive) FlashMode.OFF.imageCaptureMode else config.photo.flashMode.imageCaptureMode
        if (previousConfig.rotationSource !== config.rotationSource) {
            activeRotationSource = config.rotationSource ?: WindowManagerRotationSource(appContext)
        }
        val rotation = activeRotationSource.currentRotation()
        session?.imageCapture?.targetRotation = rotation
        session?.preview?.targetRotation = rotation
        if (video?.isActive != true) session?.videoCapture?.targetRotation = rotation
        _state.update { current ->
            current.copy(
                lens = config.lens,
                flashMode = if (extensionActive) FlashMode.OFF else config.photo.flashMode,
                error = if (current.status == CameraStatus.INTERRUPTED) current.error else null,
            )
        }
    }

    private suspend fun runUserSessionOperation(
        operation: suspend () -> Result<Unit>,
    ): Result<Unit> {
        if (closed) return Result.failure(CameraError.SessionClosed())
        recoveryJob?.cancel()
        recoveryJob = null
        recoveryAttempts = 0
        return try {
            sessionGate.run { operation() }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: CameraError.SessionClosed) {
            Result.failure(error)
        }
    }

    private suspend fun openInternal(config: CameraCoreConfig): Result<Unit> {
        if (video?.isActive == true) {
            return Result.failure(CameraError.InvalidState("stop the active recording before rebinding"))
        }
        val generation = sessionGate.begin()
        val missingCamera = missingPermissions(appContext, audioEnabled = false).firstOrNull()
        if (missingCamera != null) {
            val error = CameraError.PermissionMissing(missingCamera)
            this.config = config
            fail(error, generation)
            return Result.failure(error)
        }
        this.config = config
        photoSaves.updateLimits(config.photo.maxPendingCaptures, config.photo.maxPendingBytes)
        photoSaves.start()
        val previousZoomRatio = state.value.zoomRatio
        _state.update {
            it.copy(
                status = CameraStatus.OPENING,
                lens = config.lens,
                flashMode = config.photo.flashMode,
                error = null,
            )
        }
        lifecycleOwner.resume()

        return try {
            if (photo?.closeAndAwait(config.openTimeoutMillis) == false) {
                throw CameraError.Timeout("photo capture drain", config.openTimeoutMillis)
            }
            if (!sessionGate.isCurrent(generation)) throw CameraError.SessionClosed()
            detachCameraStateObserver()
            detachControllers()
            unbindSession()

            val cameraProvider = obtainProvider(config)
            if (!sessionGate.isCurrent(generation)) throw CameraError.SessionClosed()
            provider = cameraProvider
            val opened = bindSession(cameraProvider, config, previousZoomRatio, generation)
            val ready = withTimeoutOrNull(config.openTimeoutMillis) {
                opened.await()
                true
            } ?: false
            if (!ready) throw CameraError.Timeout("camera open", config.openTimeoutMillis)
            if (!sessionGate.isCurrent(generation)) throw CameraError.SessionClosed()
            Result.success(Unit)
        } catch (cancellation: CancellationException) {
            if (sessionGate.isCurrent(generation)) {
                sessionGate.begin()
                recoveryJob?.cancel()
                recoveryJob = null
                detachCameraStateObserver()
                detachControllers()
                unbindSession()
                _state.update {
                    it.copy(
                        status = CameraStatus.IDLE,
                        capabilities = null,
                        availableUseCases = emptySet(),
                        torchEnabled = false,
                        activeExtension = null,
                        error = null,
                    )
                }
            }
            throw cancellation
        } catch (error: CameraError) {
            if (!sessionGate.isCurrent(generation)) {
                Result.failure(CameraError.SessionClosed())
            } else {
                if (state.value.status != CameraStatus.INTERRUPTED) fail(error, generation)
                Result.failure(error)
            }
        } catch (error: Throwable) {
            val wrapped = CameraError.BindFailed(0, error)
            if (sessionGate.isCurrent(generation)) fail(wrapped, generation)
            Result.failure(wrapped)
        }
    }

    companion object {

        private const val DEFAULT_CLOSE_TIMEOUT_MILLIS = 10_000L

        /**
         * Permissions the core needs for the requested feature set.
         *
         * The library declares them in its own manifest, but declaring is not granting: hosts must
         * request them at runtime, and [open] / [startRecording] report [CameraError.PermissionMissing]
         * when they are absent.
         */
        @JvmStatic
        @JvmOverloads
        fun requiredPermissions(audioEnabled: Boolean = true): List<String> = buildList {
            add(Manifest.permission.CAMERA)
            if (audioEnabled) add(Manifest.permission.RECORD_AUDIO)
        }

        /** Subset of [requiredPermissions] that the process does not hold right now. */
        @JvmStatic
        @JvmOverloads
        fun missingPermissions(context: Context, audioEnabled: Boolean = true): List<String> =
            requiredPermissions(audioEnabled).filter { permission ->
                ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED
            }

        /** Whether the device advertises a camera for [lens]; useful before showing a camera screen. */
        @JvmStatic
        @JvmOverloads
        fun isSupported(context: Context, lens: CameraLens = CameraLens.BACK): Boolean =
            if (lens == CameraLens.FRONT) {
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)
            } else {
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
            }
    }

    private var orderlyCloseResult: kotlinx.coroutines.CompletableDeferred<Boolean>? = null

    /** Rejects new work immediately and starts bounded, asynchronous photo and video draining. */
    override fun close() {
        beginOrderlyClose(DEFAULT_CLOSE_TIMEOUT_MILLIS)
    }

    /**
     * Closes once and waits for accepted sensor callbacks, photo saves and video finalization within
     * one total budget. Returns false on timeout; forced cleanup continues and unfinished photos
     * remain journalled. Cancellation of the caller does not cancel the shared close operation.
     */
    suspend fun closeAndAwait(timeoutMillis: Long = DEFAULT_CLOSE_TIMEOUT_MILLIS): Boolean {
        require(timeoutMillis >= 0L) { "timeoutMillis must be non-negative" }
        val completion = withContext(Dispatchers.Main.immediate) { beginOrderlyClose(timeoutMillis) }
        return withTimeoutOrNull(timeoutMillis) { completion.await() } ?: false
    }

    private fun prepareClose() {
        closed = true
        sessionGate.close()
        recoveryJob?.cancel()
        recoveryJob = null
        detachCameraStateObserver(CameraError.SessionClosed())
        zoom?.close()
        focus?.close()
        photo?.close()
        _state.update { it.copy(status = CameraStatus.CLOSED) }
    }

    private fun beginOrderlyClose(timeoutMillis: Long): kotlinx.coroutines.CompletableDeferred<Boolean> {
        orderlyCloseResult?.let { return it }
        val result = kotlinx.coroutines.CompletableDeferred<Boolean>()
        orderlyCloseResult = result

        prepareClose()
        val videoController = video
        val photoController = photo
        var photoCleanup: Job? = null
        scope.launch(Dispatchers.Main) {
            var forcedVideoCleanup: Job? = null
            val completed = withTimeoutOrNull(timeoutMillis) {
                val videoFinished = async(start = CoroutineStart.UNDISPATCHED) {
                    videoController?.closeAndAwait(timeoutMillis) ?: true
                }
                val capturesDrained = photoController?.closeAndAwait(timeoutMillis) ?: true
                photoCleanup = photoSaves.close()
                photoCleanup?.join()
                val videoCompleted = videoFinished.await()
                capturesDrained && videoCompleted
            } ?: false
            if (!completed) {
                forcedVideoCleanup = videoController?.close()
                photoCleanup = photoSaves.close()
                photoSaves.forceClose()
            }
            finishClose(listOfNotNull(forcedVideoCleanup, photoCleanup))
            result.complete(completed)
        }
        return result
    }

    private fun finishClose(cleanups: List<Job>) {
        zoom?.close()
        detachControllers()
        unbindSession()
        runCatching { lifecycleOwner.destroy() }
        provider = null
        _state.update { it.copy(status = CameraStatus.CLOSED, video = VideoState.Idle) }
        if (cleanups.isEmpty()) {
            scope.cancel()
        } else {
            scope.launch { cleanups.forEach { it.join() } }.invokeOnCompletion { scope.cancel() }
        }
    }

    private suspend fun obtainProvider(config: CameraCoreConfig): ProcessCameraProvider =
        ProcessCameraProvider.getInstance(appContext)
            .awaitValue(config.openTimeoutMillis, "camera provider")

    private suspend fun bindSession(
        cameraProvider: ProcessCameraProvider,
        config: CameraCoreConfig,
        previousZoomRatio: Float,
        generation: Long,
    ): kotlinx.coroutines.CompletableDeferred<Unit> {
        val baseSelector = config.lens.selector()
        if (!cameraProvider.hasCamera(baseSelector)) {
            throw CameraError.CameraUnavailable(config.lens, null)
        }

        val resolver = ExtensionsResolver(appContext, config.extensionTimeoutMillis)
        val availableExtensions = resolver.availableModes(cameraProvider, baseSelector)
        val extension = resolver.resolve(cameraProvider, baseSelector, config.extension)
        val cameraInfo = cameraProvider.getCameraInfo(extension.selector)
        val capabilities = CameraCapabilitiesReader.read(cameraInfo, config.lens, availableExtensions)
            .copy(availableLenses = availableLenses(cameraProvider))

        val frameRateRanges = CameraCapabilitiesReader.frameRateRanges(cameraInfo)
        val profile: CaptureProfile = CaptureProfileFactory.build(
            quality = config.photo.quality,
            flashMode = config.photo.flashMode,
            extensionActive = extension.mode != ExtensionPreference.OFF,
            zeroShutterLagSupported = capabilities.zeroShutterLagSupported,
            opticalStabilizationSupported = capabilities.opticalStabilizationSupported,
            frameRateRanges = frameRateRanges,
        )
        decision = VideoStabilizationPolicy.resolve(
            requested = config.video.stabilization,
            deviceSupports = capabilities.videoStabilizationSupported,
            requestedQuality = config.video.quality,
            requestedFrameRate = config.video.frameRate,
        )

        val rotationSource = config.rotationSource ?: WindowManagerRotationSource(appContext)
        activeRotationSource = rotationSource
        // Created before binding so its Camera2 session callback can be installed on the preview use
        // case: that callback is the only way to observe AF_STATE and reject stale focus locks.
        val focusController = focus ?: FocusController(scope, stateSink).also { focus = it }
        focusController.setMeteringPointFactory(meteringPointFactory)

        val opened = cameraStateMonitor.start(generation)
        val liveData = cameraInfo.cameraState
        val observer = Observer<CameraState> {
            // CameraX forwards states asynchronously; its callback can replay a stale value.
            val cameraState = liveData.value ?: return@Observer
            if (sessionGate.isCurrent(generation)) {
                cameraStateMonitor.onCameraState(generation, cameraState.toSnapshot())
                if (cameraState.type == CameraState.Type.OPEN && state.value.status == CameraStatus.READY) {
                    onCameraOpen()
                }
            }
        }
        observedCameraState = liveData
        cameraStateObserver = observer
        // Observe before binding so a replayed OPEN cannot stand in for this binding's open.
        liveData.observeForever(observer)

        val bound = binder.bind(
            provider = cameraProvider,
            lifecycleOwner = lifecycleOwner,
            selector = extension.selector,
            config = config,
            capabilities = capabilities,
            profile = profile,
            decision = decision,
            rotation = rotationSource.currentRotation(),
            cameraInfo = cameraInfo,
            frameRateRanges = frameRateRanges,
            extensionActive = extension.mode != ExtensionPreference.OFF,
            analysisSupported = extension.imageAnalysisSupported,
            focusCallback = focusController.captureCallback,
        )
        if (!sessionGate.isCurrent(generation)) {
            bound.unbind(cameraProvider)
            throw CameraError.SessionClosed()
        }
        session = bound
        surfaceProvider?.let { bound.preview.setSurfaceProvider(it) }

        val cameraControl = bound.camera.cameraControl
        val zoomRange = android.util.Range(
            capabilities.minZoomRatio,
            capabilities.maxZoomRatio.coerceAtLeast(capabilities.minZoomRatio),
        )

        val zoomController = ZoomController(scope, stateSink)
        zoomController.attach(cameraControl, zoomRange)
        if (previousZoomRatio.isFinite() && previousZoomRatio > 0f && previousZoomRatio != 1f) {
            // Re-applies the ratio the user had before the rebind; the controller clamps it into the
            // new camera's range.
            zoomController.setZoomRatio(previousZoomRatio)
        }
        zoom = zoomController

        focusController.attach(cameraControl)

        photo = PhotoCaptureController(
            saveQueue = photoSaves,
            mainExecutor = mainExecutor,
            configProvider = { this.config.photo },
            lensProvider = { this.config.lens },
            gatewayProvider = {
                session?.imageCapture?.let(::CameraXPhotoCaptureGateway)
            },
            rotationSource = { activeRotationSource },
        )

        video = VideoRecordingController(
            scope = scope,
            mainExecutor = mainExecutor,
            stateSink = stateSink,
            configProvider = { this.config.video },
            videoGatewayProvider = {
                session?.videoCapture?.let { CameraXVideoRecordingGateway(appContext, it) }
            },
            decisionProvider = { decision },
            outputAllocator = { destination, displayName ->
                VideoOutputFactory.allocate(appContext, destination, displayName)
            },
            outputValidator = MediaExtractorVideoOutputValidator(appContext)::isPlayable,
            quarantineRecorder = { location, destination ->
                quarantinedVideoStore.record(location, destination, System.currentTimeMillis())
            },
        )

        _state.update {
            it.copy(
                status = CameraStatus.OPENING,
                lens = config.lens,
                capabilities = capabilities,
                availableUseCases = bound.useCases,
                zoomRatioRange = zoomRange.lower..zoomRange.upper,
                flashMode = config.photo.flashMode,
                activeExtension = extension.mode.takeIf { mode -> mode != ExtensionPreference.OFF },
                torchEnabled = false,
                error = null,
            )
        }

        return opened
    }

    private fun availableLenses(cameraProvider: ProcessCameraProvider): Set<CameraLens> =
        CameraLens.values().filterTo(mutableSetOf()) { cameraProvider.hasCamera(it.selector()) }

    private fun detachCameraStateObserver(cause: CameraError? = null) {
        val liveData = observedCameraState
        val observer = cameraStateObserver
        observedCameraState = null
        cameraStateObserver = null
        cameraStateMonitor.detach(cause)
        if (liveData != null && observer != null) liveData.removeObserver(observer)
    }

    private fun onCameraOpen() {
        recoveryAttempts = 0
        if (state.value.status == CameraStatus.INTERRUPTED) {
            recoveryJob?.cancel()
            recoveryJob = null
        }
    }

    private fun onSessionInterrupted(error: CameraError) {
        if (closed) return
        val videoCleanup = video?.close()
        if (error.isRecoverable) scheduleRecovery(videoCleanup)
    }

    private fun scheduleRecovery(videoCleanup: Job? = null) {
        if (closed || recoveryJob?.isActive == true ||
            !CameraRecoveryPolicy.canAttempt(recoveryAttempts)
        ) {
            return
        }
        val attempt = recoveryAttempts++
        recoveryJob = scope.launch {
            delay(CameraRecoveryPolicy.delayMillis(attempt))
            if (videoCleanup != null) {
                withTimeoutOrNull(3_000L) { videoCleanup.join() }
            }
            if (closed) return@launch
            val result = try {
                sessionGate.run { openInternal(config) }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: CameraError) {
                Result.failure(error)
            } catch (error: Throwable) {
                Result.failure(CameraError.BindFailed(0, error))
            }
            recoveryJob = null
            val failure = result.exceptionOrNull() as? CameraError
            if (failure?.isRecoverable == true) scheduleRecovery()
        }
    }

    private fun detachControllers() {
        zoom?.detach()
        zoom?.close()
        zoom = null
        focus?.detach()
        video?.close()
        video = null
        // Only this CameraX generation is detached; the CameraCore-owned save queue survives rebinds.
        photo?.close()
        photo = null
    }

    private fun fail(error: CameraError, generation: Long) {
        if (!sessionGate.isCurrent(generation)) return
        detachCameraStateObserver()
        detachControllers()
        unbindSession()
        _state.update { it.copy(status = CameraStatus.FAILED, error = error) }
        _events.tryEmit(CameraCoreEvent.SessionFailed(error))
    }

    private fun unbindSession() {
        val bound = session ?: return
        session = null
        provider?.let { currentProvider -> runCatching { bound.unbind(currentProvider) } }
    }

    // ------------------------------------------------------------------------------------ preview

    /** Attaches a preview surface. The provider survives rebinds and is re-applied automatically. */
    fun setPreviewSurfaceProvider(provider: SurfaceProvider?) {
        surfaceProvider = provider
        if (provider == null) {
            session?.preview?.setSurfaceProvider(null)
        } else {
            session?.preview?.setSurfaceProvider(provider)
        }
    }

    /**
     * Supplies the coordinate mapper for tap-to-focus, typically `PreviewView.meteringPointFactory`.
     * Without it [focusAt] reports [FocusFailure.UNSUPPORTED].
     */
    fun setMeteringPointFactory(factory: MeteringPointFactory?) {
        meteringPointFactory = factory
        focus?.setMeteringPointFactory(factory)
    }

    // -------------------------------------------------------------------------------------- photo

    /** Fires the shutter. Returns a failure only for requests rejected before reaching the sensor. */
    @JvmName("capture")
    fun capture(): Result<Unit> {
        val controller = photo ?: return Result.failure(CameraError.NotReady("no session is open"))
        if (state.value.status != CameraStatus.READY) {
            return Result.failure(CameraError.NotReady("camera status is ${state.value.status}"))
        }
        return controller.capture()
    }

    /** Number of journalled captures still owned by this core, including saves awaiting retry. */
    val pendingPhotos: Int get() = photoSaves.inFlight

    /** Retries saves within the persistent attempt limit and existing capture budget. */
    fun retryFailedPhotoSaves(): Int = photoSaves.retryFailedSaves()

    /**
     * Requests a flash change. Standard pipelines rebind asynchronously when capture mode/ZSL must
     * change; vendor extensions keep their own flash policy. Observe [state] for the applied result.
     */
    fun setFlashMode(mode: FlashMode) {
        if (closed || config.photo.flashMode == mode) return
        val updated = config.copy(photo = config.photo.copy(flashMode = mode))
        if (session == null) {
            config = updated
            _state.update { it.copy(flashMode = mode) }
            return
        }
        scope.launch {
            val result = runUserSessionOperation {
                if (state.value.activeExtension != null) {
                    applyLiveConfig(updated)
                    Result.success(Unit)
                } else {
                    openInternal(updated)
                }
            }
            val throwable = result.exceptionOrNull()
            val error = throwable as? CameraError ?: throwable?.let { CameraError.BindFailed(0, it) }
            if (!closed && error != null && state.value.error !== error) {
                stateSink.emit(CameraCoreEvent.SessionFailed(error))
            }
        }
    }

    // -------------------------------------------------------------------------------------- video

    /** Returns success when preparation is accepted, not when CameraX has emitted Start. */
    @JvmName("startRecording")
    fun startRecording(): Result<Unit> {
        val controller = video ?: return Result.failure(CameraError.NotReady("no session is open"))
        if (state.value.status != CameraStatus.READY) {
            return Result.failure(CameraError.NotReady("camera status is ${state.value.status}"))
        }
        if (session?.videoCapture == null) {
            return Result.failure(CameraError.NotReady("video use case is not bound on this device"))
        }
        // CameraX throws IllegalStateException from inside start() when audio is requested without
        // RECORD_AUDIO, which used to surface as a crash in the caller's coroutine.
        if (config.video.audioEnabled &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return Result.failure(CameraError.PermissionMissing(Manifest.permission.RECORD_AUDIO))
        }
        return controller.start()
    }

    fun stopRecording() {
        video?.stop()
    }

    fun pauseRecording(): Boolean = video?.pause() ?: false

    fun resumeRecording(): Boolean = video?.resume() ?: false

    /** Lists rejected recordings after process restart; these are not normal saved videos. */
    @JvmName("listQuarantinedVideos")
    suspend fun listQuarantinedVideos(): Result<List<QuarantinedVideo>> = withContext(Dispatchers.IO) {
        try {
            Result.success(quarantinedVideoStore.list())
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            Result.failure(
                StorageErrorPolicy.fromThrowable(error, "quarantine index")
                    ?: CameraError.StorageFailed("quarantine index", error),
            )
        }
    }

    /** Deletes one rejected recording and its durable index entry, or returns false for an unknown ID. */
    @JvmName("deleteQuarantinedVideo")
    suspend fun deleteQuarantinedVideo(id: String): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            Result.success(quarantinedVideoStore.delete(id))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            Result.failure(
                StorageErrorPolicy.fromThrowable(error, "quarantined video")
                    ?: CameraError.StorageFailed("quarantined video", error),
            )
        }
    }

    // ------------------------------------------------------------------------------- zoom / focus

    /** Absolute zoom (slider, buttons, restore). Applied immediately, no easing. */
    fun setZoomRatio(ratio: Float) {
        zoom?.setZoomRatio(ratio)
    }

    /** Relative zoom (pinch): eased towards `current * scale`. */
    fun zoomBy(scale: Float) {
        zoom?.zoomBy(scale)
    }

    /** Discrete zoom step in ratios, eased. */
    fun stepZoom(delta: Float) {
        zoom?.stepBy(delta)
    }

    /**
     * Re-applies the display rotation to the still capture use case, e.g. after a configuration
     * change. Video rotation is baked into the bound use case and needs [open] to change.
     */
    fun updateRotation() {
        session?.imageCapture?.targetRotation = activeRotationSource.currentRotation()
    }

    /** Cancels an in-flight zoom animation where it is. */
    fun cancelZoomAnimation() {
        zoom?.cancelAnimation()
    }

    suspend fun focusAt(x: Float, y: Float, size: Float = 0f): FocusState {
        val controller = focus ?: return FocusState.Failed(FocusFailure.UNSUPPORTED)
        return controller.focusAt(x, y, size)
    }

    fun cancelFocus() {
        focus?.cancel()
    }

    /** Torch (video light) toggle; independent from the still-capture flash mode. */
    @JvmName("setTorch")
    fun setTorch(enabled: Boolean): Result<Unit> {
        if (state.value.status != CameraStatus.READY) {
            return Result.failure(CameraError.NotReady("camera status is ${state.value.status}"))
        }
        val control = session?.camera?.cameraControl
            ?: return Result.failure(CameraError.NotReady("no session is open"))
        if (state.value.capabilities?.hasFlashUnit == false) {
            return Result.failure(CameraError.Unsupported("this camera has no flash unit"))
        }
        val generation = sessionGate.current()
        val future = control.enableTorch(enabled)
        future.addListener(
            {
                // CameraX reports failure through the future, not through an exception.
                val applied = runCatching { future.get() }.isSuccess
                if (applied && sessionGate.isCurrent(generation) && state.value.status == CameraStatus.READY) {
                    _state.update { it.copy(torchEnabled = enabled) }
                }
            },
            mainExecutor,
        )
        return Result.success(Unit)
    }

    /** Whether the bound camera reports a flash unit that can act as a torch. */
    val torchAvailable: Boolean get() = state.value.capabilities?.hasFlashUnit == true

    /**
     * Zoom by slider position in `0..1`, eased like [setZoomRatio].
     *
     * A position maps logarithmically onto the device range, so `1×` sits at the same place on every
     * phone instead of sliding around with the telephoto factor.
     */
    fun setZoomFraction(fraction: Float) {
        val range = state.value.zoomRatioRange
        setZoomRatio(ZoomMath.ratioForFraction(range.start, range.endInclusive, fraction))
    }

    /** Exposes the Camera2 session callback used for AF tracking (tests and advanced integrations). */
    internal val focusSessionCallback: CameraCaptureSession.CaptureCallback? get() = focus?.captureCallback
}
