package de.gmasil.converter

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.DebugTraceUtil
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import de.gmasil.converter.api.ConverterProgress
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

@UnstableApi
internal class Media3VideoTranscoder(context: Context) {
    companion object {
        private const val NAME = "Media3VideoTranscoder"
        private const val PROGRESS_INTERVAL_MILLIS = 250L
        private const val ENABLE_DEBUG_TRACE = false
    }

    private val applicationContext = context.applicationContext

    fun transcode(
        inputFile: File,
        outputFile: File,
        outputHeight: Int? = null,
        videoBitrate: Int? = null,
        audioBitrate: Int? = null,
        converterProgress: ConverterProgress?
    ): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Log.e(NAME, "Synchronous transcode must not be called on the main thread")
            return false
        }

        val mainLooper = Looper.getMainLooper()
        val handler = Handler(mainLooper)
        val result = CompletableFuture<Boolean>()
        val transformerReference = AtomicReference<Transformer?>()
        val startedAtMillis = SystemClock.elapsedRealtime()
        if (ENABLE_DEBUG_TRACE) {
            DebugTraceUtil.reset()
            DebugTraceUtil.enableTracing = true
        }

        handler.post {
            try {
                val encoderFactory = DefaultEncoderFactory.Builder(applicationContext)
                    .apply {
                        if (videoBitrate != null) {
                            setRequestedVideoEncoderSettings(
                                VideoEncoderSettings.Builder().setBitrate(videoBitrate).build()
                            )
                        }
                        if (audioBitrate != null) {
                            setRequestedAudioEncoderSettings(
                                AudioEncoderSettings.Builder().setBitrate(audioBitrate).build()
                            )
                        }
                    }
                    .build()
                val videoEffects: List<Effect> = if (outputHeight == null) {
                    emptyList()
                } else {
                    listOf(Presentation.createForHeight(outputHeight).copyWithUnsetSideRoundedTo(2))
                }
                val listener = object : Transformer.Listener {
                    override fun onCompleted(
                        composition: androidx.media3.transformer.Composition,
                        exportResult: androidx.media3.transformer.ExportResult
                    ) {
                        Log.i(
                            NAME,
                            "Export completed in ${SystemClock.elapsedRealtime() - startedAtMillis}ms; " +
                                "output=${outputFile.length()} bytes"
                        )
                        reportProgress(converterProgress, 100f)
                        result.complete(true)
                    }

                    override fun onError(
                        composition: androidx.media3.transformer.Composition,
                        exportResult: androidx.media3.transformer.ExportResult,
                        exportException: androidx.media3.transformer.ExportException
                    ) {
                        Log.e(
                            NAME,
                            "Media3 export failed: code=${exportException.errorCodeName}, " +
                                "codec=${exportException.codecInfo ?: "unknown"}",
                            exportException
                        )
                        logDebugTrace()
                        result.complete(false)
                    }

                    override fun onFallbackApplied(
                        composition: androidx.media3.transformer.Composition,
                        originalTransformationRequest: androidx.media3.transformer.TransformationRequest,
                        fallbackTransformationRequest: androidx.media3.transformer.TransformationRequest
                    ) {
                        Log.w(
                            NAME,
                            "Media3 applied fallback: $originalTransformationRequest -> " +
                                fallbackTransformationRequest
                        )
                    }
                }
                val transformer = Transformer.Builder(applicationContext)
                    .setLooper(mainLooper)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .setEncoderFactory(encoderFactory)
                    .addListener(listener)
                    .build()
                transformerReference.set(transformer)

                val editedMediaItem = EditedMediaItem.Builder(
                    MediaItem.fromUri(Uri.fromFile(inputFile))
                ).setEffects(Effects(emptyList(), videoEffects)).build()
                transformer.start(editedMediaItem, outputFile.absolutePath)

                val progressHolder = ProgressHolder()
                val progressUpdater = object : Runnable {
                    override fun run() {
                        if (result.isDone) return
                        if (transformer.getProgress(progressHolder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                            reportProgress(converterProgress, progressHolder.progress.toFloat())
                        }
                        handler.postDelayed(this, PROGRESS_INTERVAL_MILLIS)
                    }
                }
                handler.post(progressUpdater)
            } catch (exception: Exception) {
                Log.e(NAME, "Could not start Media3 export", exception)
                logDebugTrace()
                result.complete(false)
            }
        }

        return try {
            result.get() && outputFile.isValidOutput()
        } catch (exception: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(NAME, "Interrupted while waiting for Media3 export", exception)
            transformerReference.get()?.let { transformer -> handler.post { transformer.cancel() } }
            false
        } catch (exception: Exception) {
            Log.e(NAME, "Could not complete Media3 export", exception)
            false
        } finally {
            if (ENABLE_DEBUG_TRACE) {
                DebugTraceUtil.enableTracing = false
            }
        }
    }

    private fun logDebugTrace() {
        if (!ENABLE_DEBUG_TRACE) return

        val trace = DebugTraceUtil.generateTraceSummary()
        trace.chunked(3000).forEachIndexed { index, chunk ->
            Log.e("${NAME}Trace", "[$index] $chunk")
        }
    }

    private fun reportProgress(converterProgress: ConverterProgress?, percent: Float) {
        try {
            converterProgress?.accept(percent, "Converting")
        } catch (exception: Exception) {
            Log.w(NAME, "Progress callback failed", exception)
        }
    }

    private fun File.isValidOutput(): Boolean = isFile && length() > 0L
}
