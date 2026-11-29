@file:OptIn(UnstableApi::class)

package com.lopro.video

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/** Renders the project into an MP4 (H.264 + AAC) and saves it to the gallery. */
object Exporter {
    enum class State { IDLE, RUNNING, DONE, FAILED }

    var state by mutableStateOf(State.IDLE)
        private set
    var progress by mutableFloatStateOf(0f)
        private set
    var resultText by mutableStateOf("")
        private set
    var resultUri by mutableStateOf<android.net.Uri?>(null)
        private set

    private var transformer: Transformer? = null
    private val handler = Handler(Looper.getMainLooper())

    fun start(context: Context, project: Project, shortSide: Int) {
        if (state == State.RUNNING) return
        val composition: Composition = buildComposition(project, shortSide) ?: return
        val app = context.applicationContext
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val out = File(app.cacheDir, "LoProVideo_$stamp.mp4")
        state = State.RUNNING
        progress = 0f
        resultUri = null
        resultText = ""

        val t = Transformer.Builder(app)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    // copying a big file can take a moment: do it off the UI thread
                    thread {
                        try {
                            val (uri, where) = saveToGallery(app, out)
                            handler.post {
                                resultUri = uri
                                resultText = where
                                progress = 1f
                                state = State.DONE
                            }
                        } catch (e: Exception) {
                            handler.post {
                                resultText = "Не удалось сохранить: ${e.message}"
                                state = State.FAILED
                            }
                        }
                    }
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    out.delete()
                    resultText = "Ошибка экспорта: " + (exportException.message ?: exportException.errorCodeName)
                    state = State.FAILED
                }
            })
            .build()
        transformer = t
        outFile = out
        try {
            t.start(composition, out.absolutePath)
        } catch (e: Exception) {
            transformer = null
            resultText = "Ошибка экспорта: ${e.message}"
            state = State.FAILED
            return
        }
        pollProgress()
    }

    private fun pollProgress() {
        val t = transformer ?: return
        if (state != State.RUNNING) return
        val holder = ProgressHolder()
        if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
            progress = holder.progress / 100f
        }
        handler.postDelayed({ pollProgress() }, 300)
    }

    private var outFile: File? = null

    fun cancel() {
        transformer?.cancel()
        transformer = null
        outFile?.delete()
        state = State.IDLE
        progress = 0f
    }

    fun reset() {
        if (state != State.RUNNING) state = State.IDLE
    }
}
