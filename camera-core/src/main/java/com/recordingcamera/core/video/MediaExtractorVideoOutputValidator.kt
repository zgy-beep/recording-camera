package com.recordingcamera.core.video

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri

internal class MediaExtractorVideoOutputValidator(
    private val context: Context,
) {
    fun isPlayable(output: AllocatedVideoOutput, resolvedUri: Uri?): Boolean {
        val extractor = try {
            MediaExtractor()
        } catch (error: RuntimeException) {
            return false
        }
        return try {
            when (output) {
                is AppPrivateOutput -> extractor.setDataSource(output.file.absolutePath)
                is LegacyGalleryOutput -> extractor.setDataSource(output.file.absolutePath)
                else -> {
                    val uri = output.expectedUri ?: resolvedUri ?: return false
                    extractor.setDataSource(context, uri, null)
                }
            }
            (0 until extractor.trackCount).any { track ->
                extractor.getTrackFormat(track)
                    .getString(MediaFormat.KEY_MIME)
                    ?.startsWith("video/") == true
            }
        } catch (error: Exception) {
            false
        } finally {
            extractor.release()
        }
    }
}
