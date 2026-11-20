package com.recordingcamera.core

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.O)
class P0ProviderDeviceTest {
    @get:Rule
    val cameraPermission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    @Test
    fun deniedProviderOpenRollsBackAndSameCoreRecords() = runProviderTest { context, provider, core ->
        core.openForDeviceTest(providerConfig())
        provider.failNextOpen()

        val error = expectRecordingFailure(core)

        assertTrue("unexpected provider failure: $error", error is CameraError.PermissionMissing)
        assertSame(error, core.state.value.error)
        assertEquals(VideoState.Idle, core.state.value.video)
        val denied = provider.snapshot()
        assertEquals(1, denied.openAttempts)
        assertEquals(0, denied.openedCount)
        assertEquals(0, denied.closedCount)
        assertTrue("created document was not rolled back: ${denied.documents}", denied.documents.isEmpty())

        val saved = recordAndVerify(context, core, provider, expectedOpenCount = 1)
        assertEquals(ContentResolver.SCHEME_CONTENT, saved.uri.scheme)
    }

    @Test
    fun allocationTimeoutReclaimsLateProviderOutputAndSameCoreRecords() = runProviderTest { context, provider, core ->
        core.openForDeviceTest(providerConfig())
        provider.blockNextOpen()

        val error = expectRecordingFailure(core) {
            awaitProviderSnapshot(provider) { it.blockedCalls == 1 }
        }

        assertTrue("unexpected provider failure: $error", error is CameraError.Timeout)
        val timeout = error as CameraError.Timeout
        assertEquals("allocate video output", timeout.operation)
        assertEquals(10_000L, timeout.millis)
        assertEquals(VideoState.Idle, core.state.value.video)
        val blocked = provider.snapshot()
        assertEquals(1, blocked.openAttempts)
        assertEquals(0, blocked.openedCount)
        assertEquals("blocked output was not created", 1, blocked.documents.size)

        provider.releaseOpen()
        awaitProviderSnapshot(provider) {
            it.openedCount == 1 && it.closedCount == 1 && it.documents.isEmpty()
        }

        val saved = recordAndVerify(context, core, provider, expectedOpenCount = 2)
        assertEquals(ContentResolver.SCHEME_CONTENT, saved.uri.scheme)
    }

    private fun runProviderTest(
        test: suspend ProviderTestScope.(Context, ProviderClient, CameraCore) -> Unit,
    ) = kotlinx.coroutines.runBlocking {
        val context = targetContext()
        assumeTrue("a back camera is required", CameraCore.isSupported(context, CameraLens.BACK))
        val provider = ProviderClient(context)
        val core = CameraCore(context)
        var saved: SavedVideo? = null
        val scope = object : ProviderTestScope {
            override suspend fun recordAndVerify(
                context: Context,
                core: CameraCore,
                provider: ProviderClient,
                expectedOpenCount: Int,
            ): SavedVideo {
                val video = core.recordForDeviceTest(durationMillis = 2_000L)
                saved = video
                assertTrue(video.sizeBytes > 0L)
                assertVideoPlayable(context, video)
                awaitProviderSnapshot(provider) {
                    it.openedCount == expectedOpenCount &&
                        it.closedCount == expectedOpenCount &&
                        it.documents.size == 1
                }
                assertTrue(core.closeAndAwait(15_000L))
                return video
            }
        }
        try {
            provider.reset()
            scope.test(context, provider, core)
        } finally {
            provider.releaseOpen()
            core.closeAndAwait(15_000L)
            withContext(Dispatchers.Main) { core.close() }
            saved?.let {
                android.provider.DocumentsContract.deleteDocument(context.contentResolver, it.uri)
            }
            provider.reset()
        }
    }

    private suspend fun expectRecordingFailure(
        core: CameraCore,
        beforeAwait: suspend () -> Unit = {},
    ): CameraError = coroutineScope {
        val event = async(start = CoroutineStart.UNDISPATCHED) {
            core.events.first { it is CameraCoreEvent.VideoFailed || it is CameraCoreEvent.VideoSaved }
        }
        withContext(Dispatchers.Main) { core.startRecording() }.getOrThrow()
        beforeAwait()
        when (val result = withTimeout(20_000L) { event.await() }) {
            is CameraCoreEvent.VideoFailed -> result.error
            is CameraCoreEvent.VideoSaved -> throw AssertionError("recording unexpectedly saved ${result.video}")
            else -> throw AssertionError("unexpected recording event $result")
        }
    }

    private fun providerConfig() = deviceConfig(
        MediaDestination.DocumentTree(P0DocumentsProvider.treeUri(), folderName = "P0Provider"),
    )

    private interface ProviderTestScope {
        suspend fun recordAndVerify(
            context: Context,
            core: CameraCore,
            provider: ProviderClient,
            expectedOpenCount: Int,
        ): SavedVideo
    }

    private data class ProviderSnapshot(
        val openAttempts: Int,
        val blockedCalls: Int,
        val openedCount: Int,
        val closedCount: Int,
        val documents: List<String>,
    )

    private class ProviderClient(context: Context) {
        private val resolver = context.contentResolver
        private val controlUri = Uri.parse("content://${P0DocumentsProvider.AUTHORITY}")

        fun reset() {
            call(P0DocumentsProvider.METHOD_RESET)
        }

        fun failNextOpen() {
            call(P0DocumentsProvider.METHOD_FAIL_NEXT_OPEN)
        }

        fun blockNextOpen() {
            call(P0DocumentsProvider.METHOD_BLOCK_NEXT_OPEN)
        }

        fun releaseOpen() {
            call(P0DocumentsProvider.METHOD_RELEASE_OPEN)
        }

        fun snapshot(): ProviderSnapshot = call(P0DocumentsProvider.METHOD_SNAPSHOT).let { bundle ->
            ProviderSnapshot(
                openAttempts = bundle.getInt(P0DocumentsProvider.EXTRA_OPEN_ATTEMPTS),
                blockedCalls = bundle.getInt(P0DocumentsProvider.EXTRA_BLOCKED_CALLS),
                openedCount = bundle.getInt(P0DocumentsProvider.EXTRA_OPENED_COUNT),
                closedCount = bundle.getInt(P0DocumentsProvider.EXTRA_CLOSED_COUNT),
                documents = bundle.getStringArrayList(P0DocumentsProvider.EXTRA_DOCUMENTS).orEmpty(),
            )
        }

        private fun call(method: String): Bundle = requireNotNull(
            resolver.call(controlUri, method, null, null),
        ) { "provider returned no result for $method" }
    }

    private companion object {
        suspend fun awaitProviderSnapshot(
            provider: ProviderClient,
            predicate: (ProviderSnapshot) -> Boolean,
        ): ProviderSnapshot = withTimeout(15_000L) {
            var snapshot = provider.snapshot()
            while (!predicate(snapshot)) {
                delay(25L)
                snapshot = provider.snapshot()
            }
            snapshot
        }
    }
}
