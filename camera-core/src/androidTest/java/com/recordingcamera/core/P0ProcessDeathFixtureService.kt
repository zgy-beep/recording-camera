package com.recordingcamera.core

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import com.recordingcamera.core.photo.PhotoSaveQueue
import com.recordingcamera.core.photo.PhotoSaveStore
import com.recordingcamera.core.storage.PendingPhotoJournal
import com.recordingcamera.core.storage.SinkPhotoSaveStore
import com.recordingcamera.core.storage.StoredPhoto
import com.recordingcamera.core.storage.pendingCaptureDirectory
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

internal object P0ProcessDeathProtocol {
    const val MSG_PUBLISH = 1
    const val MSG_PUBLISHED = 2
    const val MSG_FAILED = 3
    const val MSG_RECOVER = 4
    const val MSG_RECOVERED = 5
    const val EXTRA_DISPLAY_NAME = "displayName"
    const val EXTRA_CAPTURED_AT = "capturedAt"
    const val EXTRA_ERROR = "error"
    const val EXTRA_URI = "uri"
    const val EXTRA_SIZE_BYTES = "sizeBytes"
    const val EXTRA_WIDTH = "width"
    const val EXTRA_HEIGHT = "height"
    const val EXTRA_LENS = "lens"
    const val EXTRA_FILE_PATH = "filePath"
    const val EXTRA_PENDING = "pending"
    const val EXTRA_DESTINATION = "destination"
    const val DESTINATION_APP_PRIVATE = "appPrivate"
    const val DESTINATION_MEDIA_STORE = "mediaStore"
    const val DESTINATION_DOCUMENT_TREE = "documentTree"
    const val GALLERY_RELATIVE_PATH = "Pictures/CameraCoreP0"

    fun destination(message: Message): MediaDestination =
        when (message.data.getString(EXTRA_DESTINATION)) {
            DESTINATION_APP_PRIVATE -> MediaDestination.AppPrivate
            DESTINATION_MEDIA_STORE -> MediaDestination.Gallery(GALLERY_RELATIVE_PATH)
            DESTINATION_DOCUMENT_TREE -> MediaDestination.DocumentTree(
                P0DocumentsProvider.treeUri(),
                folderName = "P0ProcessDeath",
            )
            else -> throw IllegalArgumentException("unknown process-death fixture destination")
        }
}

class P0ProcessDeathFixtureService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var saves: PhotoSaveQueue? = null
    private var core: CameraCore? = null
    private val messenger = Messenger(
        Handler(Looper.getMainLooper()) { message ->
            when (message.what) {
                P0ProcessDeathProtocol.MSG_PUBLISH -> {
                    publish(message)
                    true
                }
                P0ProcessDeathProtocol.MSG_RECOVER -> {
                    recover(message)
                    true
                }
                else -> false
            }
        },
    )

    override fun onBind(intent: Intent): IBinder = messenger.binder

    override fun onDestroy() {
        saves?.close()
        saves = null
        core?.close()
        core = null
        scope.cancel()
        super.onDestroy()
    }

    private fun publish(message: Message) {
        val replyTo = message.replyTo ?: return
        val capturedAt = message.data.getLong(P0ProcessDeathProtocol.EXTRA_CAPTURED_AT)
        val destination = P0ProcessDeathProtocol.destination(message)
        val delegate = SinkPhotoSaveStore(this)
        val storage = object : PhotoSaveStore {
            override suspend fun findExisting(
                entry: PendingPhotoJournal.Entry,
                destination: MediaDestination,
            ): StoredPhoto? = delegate.findExisting(entry, destination)

            override suspend fun store(
                entry: PendingPhotoJournal.Entry,
                source: File,
                destination: MediaDestination,
            ): StoredPhoto {
                val stored = delegate.store(entry, source, destination)
                val published = Message.obtain(null, P0ProcessDeathProtocol.MSG_PUBLISHED, Process.myPid(), 0).apply {
                    data = Bundle().apply {
                        putString(P0ProcessDeathProtocol.EXTRA_DISPLAY_NAME, stored.displayName)
                    }
                }
                replyTo.send(published)
                awaitCancellation()
            }
        }
        val queue = PhotoSaveQueue(
            journal = PendingPhotoJournal.create(this),
            pendingDirectory = pendingCaptureDirectory(this),
            storage = storage,
            scope = scope,
            onEvent = { event ->
                if (event is PhotoSaveQueue.Event.Failed) replyTo.send(failure(event.error))
            },
            onState = { _, _ -> },
        )
        saves = queue
        queue.updateLimits(1, 4L * 1024L * 1024L)
        queue.start()
        scope.launch(Dispatchers.IO) {
            try {
                val capture = queue.beginCapture(
                    destination = destination,
                    lens = CameraLens.BACK,
                    capturedAtMillis = capturedAt,
                ).getOrThrow()
                val bitmap = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888)
                try {
                    capture.file.outputStream().use { output ->
                        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)) {
                            throw IOException("could not encode the process-death fixture")
                        }
                    }
                } finally {
                    bitmap.recycle()
                }
                queue.onCaptured(capture)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                replyTo.send(failure(error))
            }
        }
    }

    private fun recover(message: Message) {
        val replyTo = message.replyTo ?: return
        val expectedName = requireNotNull(message.data.getString(P0ProcessDeathProtocol.EXTRA_DISPLAY_NAME))
        val core = CameraCore(this).also { this.core = it }
        scope.launch {
            val recovery = async(start = CoroutineStart.UNDISPATCHED) {
                core.events.first { event ->
                    when (event) {
                        is CameraCoreEvent.RecoveredPhoto -> event.photo.displayName == expectedName
                        is CameraCoreEvent.PhotoSaved -> event.photo.displayName == expectedName
                        is CameraCoreEvent.PhotoSaveFailed -> event.displayName == expectedName
                        else -> false
                    }
                }
            }
            try {
                core.openForDeviceTest(deviceConfig(P0ProcessDeathProtocol.destination(message)))
                when (val event = withTimeout(30_000L) { recovery.await() }) {
                    is CameraCoreEvent.RecoveredPhoto -> {
                        val photo = event.photo
                        replyTo.send(Message.obtain(null, P0ProcessDeathProtocol.MSG_RECOVERED).apply {
                            data = Bundle().apply {
                                putString(P0ProcessDeathProtocol.EXTRA_DISPLAY_NAME, photo.displayName)
                                putString(P0ProcessDeathProtocol.EXTRA_URI, photo.uri.toString())
                                putLong(P0ProcessDeathProtocol.EXTRA_CAPTURED_AT, photo.capturedAtMillis)
                                putLong(P0ProcessDeathProtocol.EXTRA_SIZE_BYTES, photo.sizeBytes)
                                putInt(P0ProcessDeathProtocol.EXTRA_WIDTH, photo.width)
                                putInt(P0ProcessDeathProtocol.EXTRA_HEIGHT, photo.height)
                                putString(P0ProcessDeathProtocol.EXTRA_LENS, photo.lens.name)
                                putString(P0ProcessDeathProtocol.EXTRA_FILE_PATH, photo.file?.absolutePath)
                                putInt(P0ProcessDeathProtocol.EXTRA_PENDING, core.pendingPhotos)
                            }
                        })
                    }
                    is CameraCoreEvent.PhotoSaved ->
                        throw AssertionError("photo was stored again instead of recovered: $expectedName")
                    is CameraCoreEvent.PhotoSaveFailed ->
                        throw AssertionError("photo recovery failed", event.error)
                    else -> throw AssertionError("unexpected recovery event $event")
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                replyTo.send(failure(error))
            } finally {
                recovery.cancel()
            }
        }
    }

    private fun failure(error: Throwable): Message =
        Message.obtain(null, P0ProcessDeathProtocol.MSG_FAILED).apply {
            data = Bundle().apply {
                putString(P0ProcessDeathProtocol.EXTRA_ERROR, error.toString())
            }
        }
}
