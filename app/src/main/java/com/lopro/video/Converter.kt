@file:OptIn(UnstableApi::class)

package com.lopro.video

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.compose.runtime.mutableStateListOf
import androidx.core.content.FileProvider
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbMatrix
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.EncoderUtil
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFmpegSessionCompleteCallback
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.LogCallback
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.StatisticsCallback
import com.arthenica.ffmpegkit.StreamInformation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// ============================================================== file facts

/** What we know about a file: used to pick the fastest way and for "Информация о файле". */
data class MediaFacts(
    val name: String,
    val durationMs: Long,
    val sizeBytes: Long,
    /** Frame size as shown (rotation already applied). */
    val width: Int,
    val height: Int,
    val hasVideo: Boolean,
    val hasAudio: Boolean,
    val container: String,
    val videoCodec: String,
    val audioCodec: String,
    val sampleRate: Int,
    val channels: Int,
    val fps: Float,
    /** Bits per second, 0 if unknown. */
    val videoBitrate: Long,
    val audioBitrate: Long,
    /** Readable lines for the info dialog. */
    val details: List<Pair<String, String>>
) {
    val ext: String get() = name.substringAfterLast('.', "").lowercase(Locale.US)
    val base: String get() = safeBase(name)
}

fun safeBase(name: String): String =
    name.substringBeforeLast('.').replace(Regex("[\\\\/:*?\"<>|%]"), "_").trim().take(60).ifBlank { "file" }

fun fileSize(context: Context, uri: Uri): Long = try {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
        if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
    } ?: 0L
} catch (_: Exception) {
    0L
}

fun sizeText(bytes: Long): String = when {
    bytes <= 0 -> "—"
    bytes >= 1L shl 30 -> String.format(Locale.US, "%.2f ГБ", bytes / 1073741824.0)
    bytes >= 1L shl 20 -> String.format(Locale.US, "%.1f МБ", bytes / 1048576.0)
    else -> String.format(Locale.US, "%.0f КБ", bytes / 1024.0)
}

private fun rateText(bitsPerSecond: Long): String = when {
    bitsPerSecond <= 0 -> ""
    bitsPerSecond >= 1_000_000 -> String.format(Locale.US, "%.1f Мбит/с", bitsPerSecond / 1e6)
    else -> "${bitsPerSecond / 1000} кбит/с"
}

private fun fpsOf(text: String?): Float {
    val t = text ?: return 0f
    val parts = t.split('/')
    val n = parts.getOrNull(0)?.toDoubleOrNull() ?: return 0f
    val d = parts.getOrNull(1)?.toDoubleOrNull() ?: 1.0
    return if (d > 0) (n / d).toFloat() else 0f
}

/** Reads a file with Android's own reader and with FFprobe (codecs, bitrates). Slow-ish: call off the UI thread. */
fun inspect(context: Context, uri: Uri): MediaFacts {
    val p = probe(context, uri)
    val name = p?.name ?: displayName(context, uri)
    val size = fileSize(context, uri)
    val info = if (!Converter.ffmpegAvailable) null else try {
        FFprobeKit.getMediaInformation(FFmpegKitConfig.getSafParameterForRead(context, uri)).mediaInformation
    } catch (_: Throwable) {
        null
    }
    val streams: List<StreamInformation> = info?.streams.orEmpty()
    fun isCover(s: StreamInformation) = s.allProperties?.optJSONObject("disposition")?.optInt("attached_pic") == 1
    val v = streams.firstOrNull { it.type == "video" && !isCover(it) }
    val a = streams.firstOrNull { it.type == "audio" }

    val probedMs = ((info?.duration?.toDoubleOrNull() ?: 0.0) * 1000).toLong()
    val duration = p?.durationMs?.takeIf { it > 0 } ?: probedMs
    var width = p?.width?.takeIf { it > 0 } ?: (v?.width?.toInt() ?: 0)
    var height = p?.height?.takeIf { it > 0 } ?: (v?.height?.toInt() ?: 0)
    if (width % 2 == 1) width -= 1
    if (height % 2 == 1) height -= 1
    val hasVideo = v != null || p?.hasVideo == true
    val hasAudio = a != null || p?.hasAudio == true
    val sampleRate = a?.sampleRate?.toIntOrNull() ?: 0
    val channels = a?.allProperties?.optInt("channels") ?: 0
    val fps = fpsOf(v?.averageFrameRate).takeIf { it > 0 } ?: fpsOf(v?.realFrameRate)
    val total = info?.bitrate?.toLongOrNull() ?: (if (duration > 0 && size > 0) size * 8000 / duration else 0L)
    val audioBitrate = a?.bitrate?.toLongOrNull() ?: 0L
    val videoBitrate = v?.bitrate?.toLongOrNull()
        ?: if (hasVideo && total > 0) max(0L, total - (audioBitrate.takeIf { it > 0 } ?: 128_000L)) else 0L

    val details = buildList {
        add("Файл" to name)
        add("Размер" to sizeText(size))
        if (duration > 0) add("Длительность" to formatPrecise(duration))
        info?.longFormat?.takeIf { it.isNotBlank() }?.let { add("Контейнер" to it) }
        if (total > 0) add("Общий битрейт" to rateText(total))
        if (v != null) {
            val profile = v.allProperties?.optString("profile").orEmpty()
            add("Видео" to listOf(
                v.codec + if (profile.isNotBlank() && profile != "null") " ($profile)" else "",
                if (width > 0) "${width}×$height" else "",
                if (fps > 0) String.format(Locale.US, "%.2f к/с", fps).replace(".00", "") else "",
                rateText(videoBitrate)
            ).filter { it.isNotBlank() }.joinToString(" · "))
        }
        streams.filter { it.type == "audio" }.forEachIndexed { i, s ->
            add((if (i == 0) "Звук" else "Звук ${i + 1}") to listOf(
                s.codec ?: "",
                s.sampleRate?.let { "$it Гц" } ?: "",
                s.channelLayout ?: "",
                rateText(s.bitrate?.toLongOrNull() ?: 0L),
                s.tags?.optString("language")?.takeIf { it.isNotBlank() && it != "und" } ?: ""
            ).filter { it.isNotBlank() }.joinToString(" · "))
        }
        val subs = streams.count { it.type == "subtitle" }
        if (subs > 0) add("Субтитры" to "дорожек: $subs")
        if (streams.any { isCover(it) }) add("Обложка" to "есть")
        info?.tags?.let { t ->
            listOf("title" to "Название", "artist" to "Исполнитель", "album" to "Альбом", "creation_time" to "Создано").forEach { (k, label) ->
                t.optString(k).takeIf { it.isNotBlank() }?.let { add(label to it) }
            }
        }
    }
    return MediaFacts(
        name, duration, size, width, height, hasVideo, hasAudio,
        info?.format ?: "", v?.codec ?: "", a?.codec ?: "", sampleRate, channels, fps,
        videoBitrate, audioBitrate, details
    )
}

// ============================================================== saving

/** Puts finished files where people look for them: Фильмы / Музыка / Картинки → Lo Pro Video. */
object MediaSaver {
    private val known = mapOf(
        "mp4" to "video/mp4", "mkv" to "video/x-matroska", "webm" to "video/webm", "avi" to "video/x-msvideo",
        "mov" to "video/quicktime", "wmv" to "video/x-ms-wmv", "flv" to "video/x-flv", "mpg" to "video/mpeg",
        "3gp" to "video/3gpp", "m4v" to "video/mp4", "ts" to "video/mp2t",
        "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "aac" to "audio/aac", "wav" to "audio/x-wav", "flac" to "audio/flac",
        "ogg" to "audio/ogg", "opus" to "audio/ogg", "wma" to "audio/x-ms-wma", "amr" to "audio/amr",
        "ac3" to "audio/ac3", "eac3" to "audio/eac3", "aiff" to "audio/x-aiff", "mka" to "audio/x-matroska",
        "gif" to "image/gif", "jpg" to "image/jpeg", "png" to "image/png", "webp" to "image/webp",
        "bmp" to "image/bmp", "tiff" to "image/tiff", "ico" to "image/x-icon"
    )

    fun mimeOf(file: File): String {
        val ext = file.extension.lowercase(Locale.US)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: known[ext] ?: "application/octet-stream"
    }

    fun save(context: Context, file: File): SavedMedia {
        val mime = mimeOf(file)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val downloads = Triple(MediaStore.Downloads.EXTERNAL_CONTENT_URI, Environment.DIRECTORY_DOWNLOADS, "Загрузки")
            val place = when (mime.substringBefore('/')) {
                "video" -> Triple(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, Environment.DIRECTORY_MOVIES, "Фильмы")
                "audio" -> Triple(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, Environment.DIRECTORY_MUSIC, "Музыка")
                "image" -> Triple(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, Environment.DIRECTORY_PICTURES, "Картинки")
                else -> downloads
            }
            return try {
                insert(context, file, mime, place)
            } catch (e: Exception) {
                // some phones refuse unusual types in the gallery: put them into Downloads instead
                if (place == downloads) throw e
                insert(context, file, mime, downloads)
            }
        }
        // Android 8–9: the app's own folder (no storage permission needed)
        val type = when (mime.substringBefore('/')) {
            "audio" -> Environment.DIRECTORY_MUSIC
            "image" -> Environment.DIRECTORY_PICTURES
            else -> Environment.DIRECTORY_MOVIES
        }
        val dir = File(context.getExternalFilesDir(type), "Lo Pro Video").apply { mkdirs() }
        var dest = File(dir, file.name)
        var n = 1
        while (dest.exists()) dest = File(dir, "${file.nameWithoutExtension} (${n++}).${file.extension}")
        file.copyTo(dest)
        file.delete()
        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", dest)
        return SavedMedia(uri, dest.name, mime, dest.absolutePath)
    }

    private fun insert(context: Context, file: File, mime: String, place: Triple<Uri, String, String>): SavedMedia {
        val (collection, dir, label) = place
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$dir/Lo Pro Video")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("Не удалось сохранить ${file.name}")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("Не удалось открыть файл для записи")
            out.use { o -> file.inputStream().use { it.copyTo(o, 256 * 1024) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        // Android adds " (1)" when the name is taken: show the real one
        val realName = try {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        } ?: file.name
        file.delete()
        return SavedMedia(uri, realName, mime, "$label/Lo Pro Video/$realName")
    }
}

// ============================================================== the queue

/**
 * The task list ("Задачи"). Jobs run one after another in the background
 * (a foreground service keeps them going when the app is closed).
 */
object Converter {
    val jobs = mutableStateListOf<ConvertJob>()

    /**
     * FFmpeg's native libraries load on this phone. The FFmpeg build is made for 64-bit processors;
     * on old 32-bit phones only the phone's own encoder works (MP4, compress, rotate, join video, JPG/PNG/WEBP).
     * Touches FFmpeg the first time: call off the main thread.
     */
    val ffmpegAvailable: Boolean by lazy {
        try {
            FFmpegKitConfig.getFFmpegVersion()
            true
        } catch (_: Throwable) {
            false
        }
    }

    const val NO_FFMPEG = "Этот формат или инструмент недоступен на вашем телефоне: у него 32-битный процессор, " +
        "а конвертер FFmpeg работает только на 64-битных. Доступно: MP4, сжатие, поворот, склейка видео, " +
        "точная обрезка видео и фото в JPG, PNG, WEBP."

    /** True while the converter screen is shown; otherwise a "done" notification is posted. */
    @Volatile
    var appVisible = false

    private var nextId = 1
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    /** The loop that takes waiting jobs one by one (touched on the main thread only). */
    private var worker: kotlinx.coroutines.Job? = null

    /** The coroutine of the job that is running now (to cancel it). */
    @Volatile
    private var running: kotlinx.coroutines.Job? = null
    @Volatile
    private var runningJob: ConvertJob? = null

    val busy: Boolean get() = jobs.any { !it.finished }
    val active: ConvertJob? get() = runningJob
    val waitingCount: Int get() = jobs.count { it.state == JobState.WAITING }

    /** Adds a job and starts the queue. Call on the main thread. */
    fun add(context: Context, title: String, inputs: List<Uri>, op: Operation): ConvertJob {
        val names = inputs.map { displayName(context, it) }
        val job = ConvertJob(nextId++, title, inputs, names, op)
        jobs.add(job)
        ensureWorker(context.applicationContext)
        return job
    }

    fun cancel(job: ConvertJob) {
        job.cancelled = true
        when (job.state) {
            JobState.WAITING -> {
                job.state = JobState.CANCELLED
                job.detail = "Отменено"
            }
            JobState.RUNNING -> if (runningJob === job) running?.cancel()
            else -> Unit
        }
    }

    fun cancelAll() {
        jobs.filter { !it.finished }.forEach { cancel(it) }
    }

    fun clearFinished() {
        jobs.removeAll { it.finished }
    }

    fun remove(job: ConvertJob) {
        if (job.finished) jobs.remove(job)
    }

    /** Puts a failed or cancelled job back into the queue. */
    fun retry(context: Context, job: ConvertJob) {
        if (!job.finished) return
        val again = ConvertJob(nextId++, job.title, job.inputs, job.names, job.op)
        val i = jobs.indexOf(job)
        if (i >= 0) jobs[i] = again else jobs.add(again)
        ensureWorker(context.applicationContext)
    }

    private fun ensureWorker(app: Context) {
        ConvertService.start(app)
        if (worker != null) return
        worker = scope.launch {
            var done = 0
            var failed = 0
            while (true) {
                val job = withContext(Dispatchers.Main) {
                    jobs.firstOrNull { it.state == JobState.WAITING } ?: run {
                        worker = null
                        null
                    }
                } ?: break
                runningJob = job
                val task = launch { process(app, job) }
                running = task
                task.join()
                running = null
                runningJob = null
                when (job.state) {
                    JobState.DONE -> done++
                    JobState.FAILED -> failed++
                    else -> Unit
                }
            }
            if (!appVisible && (done > 0 || failed > 0)) {
                val title = when {
                    failed == 0 -> "Конвертер: готово ($done)"
                    done == 0 -> "Конвертер: не получилось ($failed)"
                    else -> "Конвертер: готово $done, ошибок $failed"
                }
                ConvertService.notifyFinished(app, title, "Файлы в папках «Фильмы», «Музыка» и «Картинки» → Lo Pro Video")
            }
        }
    }

    private suspend fun process(app: Context, job: ConvertJob) {
        job.state = JobState.RUNNING
        job.progress = 0f
        job.detail = "Подготовка…"
        val dir = File(app.cacheDir, "convert/${job.id}").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val outputs = Engine(app, job, dir).run()
            if (outputs.isEmpty() || outputs.any { !it.exists() || it.length() == 0L }) {
                throw ConvertException("Получился пустой файл")
            }
            job.detail = "Сохраняю…"
            val saved = withContext(Dispatchers.IO) { outputs.map { MediaSaver.save(app, it) } }
            withContext(Dispatchers.Main) { job.results.addAll(saved) }
            job.progress = 1f
            job.detail = if (saved.size == 1) saved[0].where else "Файлов: ${saved.size} · ${saved[0].where.substringBeforeLast('/')}"
            job.state = JobState.DONE
        } catch (e: Throwable) {
            if (job.cancelled || e is CancelledByUser || e is kotlinx.coroutines.CancellationException) {
                job.state = JobState.CANCELLED
                job.detail = "Отменено"
            } else {
                job.state = JobState.FAILED
                job.detail = if (e is LinkageError || e is ExceptionInInitializerError) Converter.NO_FFMPEG
                else e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            }
        } finally {
            dir.deleteRecursively()
            withContext(NonCancellable + Dispatchers.Main) { releaseAccess(app, job) }
        }
    }

    /** Gives back the long-term read access to the picked files, unless the editor or another job still needs them. */
    private fun releaseAccess(app: Context, job: ConvertJob) {
        val mine = job.inputs + listOfNotNull((job.op as? Operation.AddAudio)?.music)
        val p = Editor.project
        val used = (p.videos.map { it.uri } + p.audios.map { it.uri } +
            jobs.filter { !it.finished && it !== job }.flatMap { j -> j.inputs + listOfNotNull((j.op as? Operation.AddAudio)?.music) }).toSet()
        for (uri in mine) {
            if (uri in used) continue
            try {
                app.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
        }
    }
}

// ============================================================== the work

/** An identity colour matrix: makes the phone's encoder really re-encode (otherwise it may just copy). */
private val FORCE_ENCODE: Effect = object : RgbMatrix {
    private val identity = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
    override fun getMatrix(presentationTimeUs: Long, useHdr: Boolean): FloatArray = identity
}

private val MP4_VIDEO = setOf("h264", "hevc", "mpeg4", "av1")
private val MP4_AUDIO = setOf("aac", "mp3", "alac", "ac3", "eac3", "opus", "flac")
private val COPY_EXTS = setOf(
    "mp4", "m4v", "mov", "mkv", "webm", "avi", "3gp", "flv", "ts", "mpg", "mpeg", "wmv",
    "mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "wma", "amr", "ac3", "mka"
)
private val MP4_LIKE = setOf("mp4", "m4v", "mov", "m4a", "3gp")

private fun sec(ms: Long) = String.format(Locale.US, "%.3f", ms / 1000.0)
private fun num(v: Float) = String.format(Locale.US, "%.2f", v)
private fun even(v: Int) = max(2, v - v % 2)

/** Does one job. Every output file is written into [dir]. */
private class Engine(val app: Context, val job: ConvertJob, val dir: File) {

    suspend fun run(): List<File> = when (val op = job.op) {
        is Operation.Convert -> convert(op)
        is Operation.Trim -> trim(op)
        is Operation.Split -> split(op)
        is Operation.JoinVideo -> joinVideo(op)
        is Operation.JoinAudio -> joinAudio(op)
        is Operation.AddAudio -> addAudio(op)
        Operation.Mute -> mute()
        Operation.ExtractAudio -> extractAudio()
        is Operation.Compress -> compress(op)
        is Operation.Rotate -> rotate(op)
        is Operation.Volume -> volume(op)
    }

    // ---------------------------------------------------------------- helpers

    private suspend fun facts(i: Int = 0): MediaFacts = facts(job.inputs[i])

    private suspend fun facts(uri: Uri): MediaFacts = withContext(Dispatchers.IO) {
        job.detail = "Читаю файл…"
        inspect(app, uri)
    }

    /** FFmpeg's name for a picked file (opens it; use once per command). */
    private fun saf(uri: Uri): String {
        if (!Converter.ffmpegAvailable) throw ConvertException(Converter.NO_FFMPEG)
        return FFmpegKitConfig.getSafParameterForRead(app, uri)
    }
    private fun input(i: Int = 0) = saf(job.inputs[i])
    private fun out(name: String) = File(dir, name)

    private fun faststart(ext: String) = if (ext in MP4_LIKE) listOf("-movflags", "+faststart") else emptyList()
    private fun hevcTag(f: MediaFacts, ext: String) = if (f.videoCodec == "hevc" && ext in MP4_LIKE) listOf("-tag:v", "hvc1") else emptyList()

    /** Frame size for a wanted short side (0 = keep), keeping the shape. */
    private fun sizeFor(f: MediaFacts, shortSide: Int): Pair<Int, Int> {
        val w = f.width
        val h = f.height
        if (w <= 0 || h <= 0 || shortSide <= 0 || shortSide >= min(w, h)) return w to h
        return if (w <= h) shortSide to even((h.toLong() * shortSide / w).toInt())
        else even((w.toLong() * shortSide / h).toInt()) to shortSide
    }

    private fun bitrateFor(w: Int, h: Int, bitsPerPixel: Float): Long = (w.toLong() * h * 30 * bitsPerPixel).toLong()

    /** Video bitrate for the chosen quality at the new size. */
    private fun videoBitrate(f: MediaFacts, q: VQuality, w: Int, h: Int): Int {
        val pixels = max(1L, w.toLong() * h)
        val br = if (q == VQuality.ORIGINAL) {
            f.videoBitrate.takeIf { it > 0 }?.let { it * pixels / max(1L, f.width.toLong() * f.height) }
                ?: bitrateFor(w, h, VQuality.HIGH.bitsPerPixel)
        } else {
            bitrateFor(w, h, q.bitsPerPixel)
        }
        return br.coerceIn(250_000L, 25_000_000L).toInt()
    }

    private fun audioKbps(f: MediaFacts): Int =
        (f.audioBitrate / 1000).toInt().takeIf { it > 0 }?.coerceIn(96, 320) ?: 192

    private fun audioTargetForExt(ext: String): Target = when (ext) {
        "mp3" -> Target.MP3
        "wav" -> Target.WAV
        "flac" -> Target.FLAC
        "ogg", "oga" -> Target.OGG
        "opus" -> Target.OPUS
        "wma" -> Target.WMA
        "amr" -> Target.AMR
        "ac3" -> Target.AC3
        "aif", "aiff" -> Target.AIFF
        else -> Target.M4A
    }

    // ---------------------------------------------------------------- engines

    /** Runs one FFmpeg command; progress from [from] to [to] using the output time. */
    private suspend fun ffmpeg(args: List<String>, durationMs: Long, from: Float = 0f, to: Float = 1f) {
        if (job.cancelled) throw CancelledByUser()
        if (!Converter.ffmpegAvailable) throw ConvertException(Converter.NO_FFMPEG)
        val tail = ArrayDeque<String>()
        suspendCancellableCoroutine<Unit> { cont ->
            val session = FFmpegKit.executeWithArgumentsAsync(
                (listOf("-hide_banner", "-y") + args).toTypedArray(),
                FFmpegSessionCompleteCallback { s ->
                    val rc = s.returnCode
                    when {
                        ReturnCode.isSuccess(rc) -> cont.resume(Unit)
                        ReturnCode.isCancel(rc) || job.cancelled -> cont.resumeWithException(CancelledByUser())
                        else -> cont.resumeWithException(ConvertException(ffmpegError(tail)))
                    }
                },
                LogCallback { log ->
                    synchronized(tail) {
                        tail.addLast(log.message ?: "")
                        while (tail.size > 120) tail.removeFirst()
                    }
                },
                StatisticsCallback { st ->
                    if (durationMs > 0) {
                        val f = (st.time.toDouble() / durationMs).toFloat().coerceIn(0f, 1f)
                        job.progress = from + (to - from) * f
                    }
                }
            )
            cont.invokeOnCancellation { FFmpegKit.cancel(session.sessionId) }
        }
    }

    /** The useful part of FFmpeg's output when it fails. */
    private fun ffmpegError(tail: ArrayDeque<String>): String {
        val lines = synchronized(tail) { tail.joinToString("") }.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val keys = listOf("error", "invalid", "not supported", "could not", "unknown", "no such", "does not contain",
            "unsupported", "failed", "not found", "permission denied", "incorrect", "too many")
        val useful = lines.filter { l -> keys.any { l.contains(it, ignoreCase = true) } && !l.startsWith("Conversion failed") }
        val text = (useful.takeLast(2).ifEmpty { lines.takeLast(1) }).joinToString(" · ")
        return "FFmpeg: " + text.take(220).ifBlank { "неизвестная ошибка" }
    }

    /** Encodes with the phone's own (hardware) encoder through Media3 Transformer. */
    private suspend fun transformer(input: Any, outFile: File, videoMime: String, bitrate: Int, from: Float = 0f, to: Float = 1f) {
        if (job.cancelled) throw CancelledByUser()
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Unit> { cont ->
                val handler = Handler(Looper.getMainLooper())
                var t: Transformer? = null
                val holder = ProgressHolder()
                val poll = object : Runnable {
                    override fun run() {
                        val tr = t ?: return
                        if (tr.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                            job.progress = from + (to - from) * holder.progress / 100f
                        }
                        handler.postDelayed(this, 300)
                    }
                }

                fun done(error: Throwable?) {
                    handler.removeCallbacks(poll)
                    t = null
                    if (!cont.isActive) return
                    if (error == null) cont.resume(Unit) else cont.resumeWithException(error)
                }
                try {
                    val encoders = DefaultEncoderFactory.Builder(app).apply {
                        if (bitrate > 0) setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate).build())
                    }.build()
                    val tr = Transformer.Builder(app)
                        .setVideoMimeType(videoMime)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .setEncoderFactory(encoders)
                        .addListener(object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) = done(null)

                            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) =
                                done(ConvertException("Кодировщик телефона: " + (exportException.message ?: exportException.errorCodeName)))
                        })
                        .build()
                    t = tr
                    when (input) {
                        is Composition -> tr.start(input, outFile.absolutePath)
                        is EditedMediaItem -> tr.start(input, outFile.absolutePath)
                        else -> throw IllegalArgumentException()
                    }
                    handler.post(poll)
                } catch (e: Exception) {
                    done(ConvertException("Кодировщик телефона: ${e.message}"))
                }
                cont.invokeOnCancellation {
                    handler.post {
                        handler.removeCallbacks(poll)
                        t?.cancel()
                        t = null
                    }
                }
            }
        }
    }

    private fun editedItem(uri: Uri, effects: List<Effect>, removeAudio: Boolean, clipFromMs: Long = -1, clipToMs: Long = -1): EditedMediaItem {
        val item = MediaItem.Builder().setUri(uri).apply {
            if (clipFromMs >= 0) {
                setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder().setStartPositionMs(clipFromMs).setEndPositionMs(clipToMs).build()
                )
            }
        }.build()
        return EditedMediaItem.Builder(item).setRemoveAudio(removeAudio).setEffects(Effects(emptyList(), effects)).build()
    }

    /**
     * MP4 (H.264/H.265 + AAC): first the phone's hardware encoder; if it can't read or encode this file,
     * FFmpeg with the phone's encoder, then FFmpeg's own MPEG-4 encoder. [software] builds the FFmpeg
     * command without the video codec and the output name.
     */
    private suspend fun encodeMp4(
        item: EditedMediaItem, outFile: File, bitrate: Int, durationMs: Long, hevc: Boolean,
        software: (videoCodec: List<String>) -> List<String>
    ): File {
        val first = try {
            transformer(item, outFile, if (hevc) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264, bitrate)
            return outFile
        } catch (e: ConvertException) {
            e
        }
        if (!Converter.ffmpegAvailable) throw first
        var last = first
        for (codec in listOf(
            listOf("-c:v", "h264_mediacodec", "-b:v", "$bitrate"),
            listOf("-c:v", "mpeg4", "-b:v", "${min(bitrate.toLong() * 3 / 2, 30_000_000L)}", "-pix_fmt", "yuv420p")
        )) {
            job.detail = "Пробую другой способ…"
            job.progress = 0f
            try {
                ffmpeg(software(codec) + faststart(outFile.extension) + outFile.path, durationMs)
                return outFile
            } catch (e: ConvertException) {
                last = e
            }
        }
        throw ConvertException("${first.message}\n${last.message}")
    }

    // ---------------------------------------------------------------- convert

    private suspend fun convert(op: Operation.Convert): List<File> {
        if (op.target.kind == MediaKind.IMAGE) return listOf(image(op.target, op.image))
        val f = facts()
        return when {
            op.target == Target.GIF -> listOf(gif(f, op.video))
            op.target.kind == MediaKind.VIDEO -> listOf(video(f, op.target, op.video))
            else -> listOf(audio(f, op.target, op.audio, ""))
        }
    }

    private fun canCopy(target: Target, f: MediaFacts, keepAudio: Boolean): Boolean {
        val v = f.videoCodec
        val a = if (keepAudio) f.audioCodec else ""
        return when (target) {
            Target.MP4 -> v in MP4_VIDEO && (a.isEmpty() || a in MP4_AUDIO)
            Target.MP4_HEVC -> v == "hevc" && (a.isEmpty() || a in MP4_AUDIO)
            Target.MOV -> v in setOf("h264", "hevc", "mpeg4", "prores", "mjpeg") &&
                (a.isEmpty() || a in setOf("aac", "mp3", "alac", "ac3", "pcm_s16le", "pcm_s24le"))
            Target.MKV -> v.isNotEmpty()
            Target.WEBM -> v in setOf("vp8", "vp9", "av1") && (a.isEmpty() || a in setOf("opus", "vorbis"))
            else -> false
        }
    }

    private suspend fun video(f: MediaFacts, target: Target, o: VideoOptions): File {
        if (!f.hasVideo) throw ConvertException("В файле нет видео")
        val keepAudio = !o.removeAudio && f.hasAudio
        val shortSide = if (target == Target.THREE_GP && o.shortSide == 0) 360 else o.shortSide
        val (w, h) = sizeFor(f, shortSide)
        val resize = w != f.width || h != f.height
        val outFile = out("${f.base}.${target.ext}")
        val audioMap = if (keepAudio) listOf("-map", "0:a:0") else emptyList()

        // 1) fastest, no quality loss: just put the same streams into the new container
        if (o.quality == VQuality.ORIGINAL && !resize && canCopy(target, f, keepAudio)) {
            job.detail = "Меняю формат без перекодирования…"
            try {
                ffmpeg(
                    listOf("-i", input(), "-map", "0:v:0") + audioMap + (if (keepAudio) emptyList() else listOf("-an")) +
                        listOf("-c", "copy") + hevcTag(f, target.ext) + faststart(target.ext) + outFile.path,
                    f.durationMs
                )
                return outFile
            } catch (_: ConvertException) {
                job.progress = 0f
            }
        }

        val bitrate = videoBitrate(f, o.quality, w, h)
        val scale = if (resize) listOf("-vf", "scale=$w:$h") else listOf("-vf", "scale=trunc(iw/2)*2:trunc(ih/2)*2")
        fun softwareBase(codec: List<String>) =
            listOf("-i", input(), "-map", "0:v:0") + audioMap + scale + codec +
                (if (keepAudio) listOf("-c:a", "aac", "-b:a", "160k") else listOf("-an"))

        val effects = buildList {
            if (resize) add(Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT))
            if (o.quality != VQuality.ORIGINAL) add(FORCE_ENCODE)
        }
        job.detail = "Конвертирую…"
        when (target) {
            Target.MP4, Target.MP4_HEVC -> {
                val hevc = target == Target.MP4_HEVC && hevcSupported()
                // H.265 needs about 40% less data for the same picture
                val br = if (hevc) bitrate * 6 / 10 else bitrate
                if (target == Target.MP4_HEVC && !hevc) job.detail = "Телефон не умеет H.265 — делаю H.264…"
                return encodeMp4(editedItem(job.inputs[0], effects, !keepAudio), outFile, br, f.durationMs, hevc, ::softwareBase)
            }
            Target.MOV, Target.MKV -> {
                // the phone's encoder makes H.264 in MP4, then FFmpeg moves it into MOV/MKV without re-encoding
                val tmp = out("encoded_${job.id}.mp4")
                val encoded = try {
                    transformer(editedItem(job.inputs[0], effects, !keepAudio), tmp, MimeTypes.VIDEO_H264, bitrate, 0f, 0.95f)
                    true
                } catch (_: ConvertException) {
                    false
                }
                if (encoded) {
                    ffmpeg(listOf("-i", tmp.path, "-map", "0", "-c", "copy") + faststart(target.ext) + outFile.path, f.durationMs, 0.95f, 1f)
                    tmp.delete()
                    return outFile
                }
                job.detail = "Пробую другой способ…"
                ffmpeg(softwareBase(listOf("-c:v", "mpeg4", "-b:v", "${bitrate * 3 / 2}", "-pix_fmt", "yuv420p")) + faststart(target.ext) + outFile.path, f.durationMs)
                return outFile
            }
            else -> {
                val v = softwareVideo(target, bitrate)
                val a = if (keepAudio) softwareAudio(target) else listOf("-an")
                ffmpeg(listOf("-i", input(), "-map", "0:v:0") + audioMap + scale + v + a + outFile.path, f.durationMs)
                return outFile
            }
        }
    }

    private fun softwareVideo(target: Target, bitrate: Int): List<String> {
        val older = min(bitrate.toLong() * 3 / 2, 30_000_000L).toString()
        return when (target) {
            Target.WEBM -> listOf("-c:v", "libvpx-vp9", "-b:v", "${bitrate * 8 / 10}", "-deadline", "realtime", "-cpu-used", "8", "-row-mt", "1")
            Target.AVI -> listOf("-c:v", "mpeg4", "-vtag", "xvid", "-b:v", older, "-pix_fmt", "yuv420p")
            Target.WMV -> listOf("-c:v", "wmv2", "-b:v", older, "-pix_fmt", "yuv420p")
            Target.FLV -> listOf("-c:v", "flv", "-b:v", older, "-pix_fmt", "yuv420p")
            Target.MPG -> listOf("-c:v", "mpeg2video", "-b:v", older, "-maxrate", older, "-bufsize", older, "-pix_fmt", "yuv420p", "-f", "vob")
            else -> listOf("-c:v", "mpeg4", "-b:v", older, "-pix_fmt", "yuv420p")
        }
    }

    private fun softwareAudio(target: Target): List<String> = when (target) {
        Target.WEBM -> listOf("-c:a", "libopus", "-b:a", "128k")
        Target.AVI -> listOf("-c:a", "libmp3lame", "-b:a", "192k")
        Target.WMV -> listOf("-c:a", "wmav2", "-b:a", "160k")
        Target.FLV -> listOf("-c:a", "libmp3lame", "-b:a", "128k", "-ar", "44100")
        Target.MPG -> listOf("-c:a", "mp2", "-b:a", "192k", "-ar", "48000")
        Target.THREE_GP -> listOf("-c:a", "aac", "-b:a", "96k", "-ar", "44100")
        else -> listOf("-c:a", "aac", "-b:a", "160k")
    }

    private fun hevcSupported(): Boolean = try {
        EncoderUtil.getSupportedEncoders(MimeTypes.VIDEO_H265).isNotEmpty()
    } catch (_: Exception) {
        false
    }

    private suspend fun gif(f: MediaFacts, o: VideoOptions): File {
        if (!f.hasVideo) throw ConvertException("В файле нет видео")
        val outFile = out("${f.base}.gif")
        val width = even(if (f.width > 0) min(o.gifWidth, f.width) else o.gifWidth)
        val length = if (o.gifSeconds > 0) min(f.durationMs, o.gifSeconds * 1000L) else f.durationMs
        val filter = "fps=${o.gifFps},scale=$width:-2:flags=lanczos,split[s0][s1];" +
            "[s0]palettegen=max_colors=200:stats_mode=diff[p];[s1][p]paletteuse=dither=bayer:bayer_scale=4:diff_mode=rectangle"
        job.detail = "Делаю GIF…"
        ffmpeg(
            listOf("-i", input()) + (if (o.gifSeconds > 0) listOf("-t", "${o.gifSeconds}") else emptyList()) +
                listOf("-vf", filter, "-an", "-loop", "0", outFile.path),
            length
        )
        return outFile
    }

    private fun audioCodec(target: Target, o: AudioOptions): List<String> {
        val br = o.bitrate
        return when (target) {
            Target.MP3 -> listOf("-c:a", "libmp3lame", "-b:a", "${br}k")
            Target.M4A -> listOf("-c:a", "aac", "-b:a", "${br}k", "-movflags", "+faststart")
            Target.WAV -> listOf("-c:a", "pcm_s16le")
            Target.FLAC -> listOf("-c:a", "flac")
            Target.OGG -> listOf("-c:a", "libvorbis", "-b:a", "${br}k")
            Target.OPUS -> listOf("-c:a", "libopus", "-b:a", "${min(br, 256)}k")
            Target.WMA -> listOf("-c:a", "wmav2", "-b:a", "${min(br, 192)}k")
            Target.AMR -> listOf("-c:a", "libopencore_amrnb", "-b:a", "12.2k")
            Target.AC3 -> listOf("-c:a", "ac3", "-b:a", "${max(br, 96)}k")
            Target.AIFF -> listOf("-c:a", "pcm_s16be")
            else -> throw ConvertException("Это не аудиоформат")
        }
    }

    /** Sample rate, channels and volume for an audio output. */
    private fun audioShape(f: MediaFacts, target: Target, o: AudioOptions): List<String> {
        val args = mutableListOf<String>()
        when {
            o.volume == AudioOptions.NORMALIZE -> args += listOf("-af", "loudnorm=I=-16:TP=-1.5:LRA=11")
            o.volume != 1f -> args += listOf("-af", "volume=${num(o.volume)}")
        }
        val rate = when {
            target == Target.AMR -> 8000
            target == Target.OPUS -> 0 // Opus always works at 48 kHz, FFmpeg converts by itself
            o.sampleRate > 0 -> o.sampleRate
            // loudnorm works at 192 kHz inside: say which rate we want back
            o.volume == AudioOptions.NORMALIZE -> f.sampleRate.takeIf { it in 8000..48000 } ?: 44100
            target in setOf(Target.MP3, Target.WMA, Target.AC3) && f.sampleRate > 48000 -> 48000
            else -> 0
        }
        if (rate > 0) args += listOf("-ar", "$rate")
        val ch = when {
            target == Target.AMR -> 1
            o.channels > 0 -> o.channels
            f.channels > 2 && target in setOf(Target.MP3, Target.WMA, Target.OGG) -> 2
            else -> 0
        }
        if (ch > 0) args += listOf("-ac", "$ch")
        return args
    }

    private suspend fun audio(f: MediaFacts, target: Target, o: AudioOptions, suffix: String): File {
        if (!f.hasAudio) throw ConvertException("В файле нет звука")
        val outFile = out("${f.base}$suffix.${target.ext}")
        job.detail = "Конвертирую звук…"
        ffmpeg(listOf("-i", input(), "-map", "0:a:0", "-vn") + audioShape(f, target, o) + audioCodec(target, o) + outFile.path, f.durationMs)
        return outFile
    }

    private suspend fun image(target: Target, o: ImageOptions): File {
        val uri = job.inputs[0]
        job.detail = "Открываю картинку…"
        val name = displayName(app, uri)
        val outFile = out("${safeBase(name)}.${target.ext}")
        val longSide = when {
            target == Target.ICO -> 256
            o.longSide > 0 -> o.longSide
            else -> 6000
        }
        val bitmap = withContext(Dispatchers.IO) {
            try {
                decodeImage(uri, longSide)
            } catch (_: OutOfMemoryError) {
                decodeImage(uri, min(longSide, 3000))
            }
        } ?: throw ConvertException("Не удалось открыть картинку")
        job.progress = 0.3f
        job.detail = "Сохраняю ${target.label}…"
        withContext(Dispatchers.IO) {
            when (target) {
                Target.JPG -> outFile.outputStream().use { onWhite(bitmap).compress(Bitmap.CompressFormat.JPEG, o.quality, it) }
                Target.PNG -> outFile.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                Target.WEBP -> outFile.outputStream().use {
                    @Suppress("DEPRECATION")
                    val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
                    bitmap.compress(format, o.quality, it)
                }
                else -> Unit
            }
        }
        if (target in setOf(Target.BMP, Target.TIFF, Target.ICO)) {
            val png = out("source_${job.id}.png")
            withContext(Dispatchers.IO) {
                png.outputStream().use { (if (target == Target.BMP) onWhite(bitmap) else bitmap).compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            ffmpeg(listOf("-i", png.path) + (if (target == Target.BMP) listOf("-pix_fmt", "bgr24") else emptyList()) + outFile.path, 0)
            png.delete()
        }
        job.progress = 1f
        return outFile
    }

    /** Opens any picture Android can read (JPG, PNG, WEBP, HEIC, GIF, BMP…), turned the right way up and not larger than [longSide]. */
    private fun decodeImage(uri: Uri, longSide: Int): Bitmap? {
        if (Build.VERSION.SDK_INT >= 28) {
            val source = ImageDecoder.createSource(app.contentResolver, uri)
            return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width
                val h = info.size.height
                val big = max(w, h)
                if (big > longSide) {
                    val k = longSide.toFloat() / big
                    decoder.setTargetSize(max(1, (w * k).roundToInt()), max(1, (h * k).roundToInt()))
                }
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        app.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= longSide) sample *= 2
        val raw = app.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        val rotation = try {
            val orientation = app.contentResolver.openInputStream(uri)?.use {
                android.media.ExifInterface(it).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)
            }
            when (orientation) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (_: Exception) {
            0
        }
        val k = min(1f, longSide.toFloat() / max(raw.width, raw.height))
        if (rotation == 0 && k >= 1f) return raw
        val m = Matrix().apply {
            postScale(k, k)
            postRotate(rotation.toFloat())
        }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
    }

    /** JPG and BMP have no transparency: put the picture on white. */
    private fun onWhite(b: Bitmap): Bitmap {
        if (!b.hasAlpha()) return b
        val out = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
        Canvas(out).apply {
            drawColor(Color.WHITE)
            drawBitmap(b, 0f, 0f, null)
        }
        return out
    }

    // ---------------------------------------------------------------- tools

    private suspend fun trim(op: Operation.Trim): List<File> {
        val f = facts()
        val start = op.startMs.coerceAtLeast(0)
        val end = if (f.durationMs > 0) min(op.endMs, f.durationMs) else op.endMs
        val length = end - start
        if (length < 100) throw ConvertException("Слишком короткий кусок")
        if (!op.exact) {
            val ext = f.ext.takeIf { it in COPY_EXTS } ?: if (f.hasVideo) "mkv" else "mka"
            val outFile = out("${f.base}_cut.$ext")
            job.detail = "Режу без перекодирования…"
            try {
                ffmpeg(
                    listOf("-ss", sec(start), "-i", input(), "-t", sec(length), "-map", "0:v:0?", "-map", "0:a?",
                        "-c", "copy", "-avoid_negative_ts", "make_zero") + hevcTag(f, ext) + faststart(ext) + outFile.path,
                    length
                )
                return listOf(outFile)
            } catch (_: ConvertException) {
                job.detail = "Быстрый способ не подошёл — режу точно…"
                job.progress = 0f
            }
        }
        if (f.hasVideo) {
            val outFile = out("${f.base}_cut.mp4")
            val keepAudio = f.hasAudio
            val br = videoBitrate(f, VQuality.ORIGINAL, f.width, f.height)
            job.detail = "Режу точно (с перекодированием)…"
            return listOf(
                encodeMp4(editedItem(job.inputs[0], listOf(FORCE_ENCODE), !keepAudio, start, end), outFile, br, length, false) { codec ->
                    listOf("-ss", sec(start), "-i", input(), "-t", sec(length), "-map", "0:v:0") +
                        (if (keepAudio) listOf("-map", "0:a:0") else emptyList()) +
                        listOf("-vf", "scale=trunc(iw/2)*2:trunc(ih/2)*2") + codec +
                        (if (keepAudio) listOf("-c:a", "aac", "-b:a", "160k") else listOf("-an"))
                }
            )
        }
        val target = audioTargetForExt(f.ext)
        val o = AudioOptions(bitrate = audioKbps(f))
        val outFile = out("${f.base}_cut.${target.ext}")
        job.detail = "Режу точно…"
        ffmpeg(listOf("-ss", sec(start), "-i", input(), "-t", sec(length), "-map", "0:a:0", "-vn") +
            audioShape(f, target, o) + audioCodec(target, o) + outFile.path, length)
        return listOf(outFile)
    }

    private suspend fun split(op: Operation.Split): List<File> {
        val f = facts()
        if (op.partMs < 1000) throw ConvertException("Слишком короткие части")
        val ext = f.ext.takeIf { it in COPY_EXTS } ?: if (f.hasVideo) "mkv" else "mka"
        val parts = File(dir, "parts").apply { mkdirs() }
        job.detail = "Разрезаю на части…"
        ffmpeg(
            listOf("-i", input(), "-map", "0:v:0?", "-map", "0:a?", "-c", "copy", "-f", "segment",
                "-segment_time", sec(op.partMs), "-reset_timestamps", "1", "-segment_start_number", "1") +
                hevcTag(f, ext) +
                (if (ext in MP4_LIKE) listOf("-segment_format_options", "movflags=+faststart") else emptyList()) +
                File(parts, "part%03d.$ext").path,
            f.durationMs
        )
        val files = parts.listFiles().orEmpty().filter { it.length() > 0 }.sortedBy { it.name }
        return files.mapIndexed { i, file ->
            File(dir, "${f.base}_part${"%02d".format(Locale.US, i + 1)}.$ext").also { file.renameTo(it) }
        }
    }

    private suspend fun joinVideo(op: Operation.JoinVideo): List<File> {
        val all = job.inputs.indices.map { facts(it) }
        all.firstOrNull { !it.hasVideo }?.let { throw ConvertException("В файле «${it.name}» нет видео") }
        val first = all[0]
        val ratio = if (op.aspect > 0) op.aspect else first.width.toFloat() / max(1, first.height)
        val short = op.shortSide
        val (w, h) = if (ratio >= 1f) even((short * ratio).roundToInt()) to short else short to even((short / ratio).roundToInt())
        val items = job.inputs.map { uri ->
            EditedMediaItem.Builder(MediaItem.fromUri(uri))
                .setEffects(Effects(emptyList(), listOf(Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT), FORCE_ENCODE)))
                .build()
        }
        val sequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO)).addItems(items).build()
        val composition = Composition.Builder(listOf(sequence)).build()
        val outFile = out("${first.base}_joined.mp4")
        job.detail = "Склеиваю ${all.size} видео…"
        transformer(composition, outFile, MimeTypes.VIDEO_H264, bitrateFor(w, h, VQuality.HIGH.bitsPerPixel).toInt())
        return listOf(outFile)
    }

    private suspend fun joinAudio(op: Operation.JoinAudio): List<File> {
        val all = job.inputs.indices.map { facts(it) }
        all.firstOrNull { !it.hasAudio }?.let { throw ConvertException("В файле «${it.name}» нет звука") }
        val n = all.size
        val args = mutableListOf<String>()
        job.inputs.forEach { args += listOf("-i", saf(it)) }
        val labels = (0 until n).joinToString("") { "[$it:a:0]" }
        args += listOf("-filter_complex", "${labels}concat=n=$n:v=0:a=1[a]", "-map", "[a]")
        val maxRate = all.maxOf { it.sampleRate }
        when {
            op.target == Target.AMR -> args += listOf("-ar", "8000", "-ac", "1")
            op.target in setOf(Target.MP3, Target.WMA, Target.AC3) && maxRate > 48000 -> args += listOf("-ar", "48000")
        }
        val outFile = out("${all[0].base}_joined.${op.target.ext}")
        job.detail = "Склеиваю $n файлов…"
        ffmpeg(args + audioCodec(op.target, AudioOptions(bitrate = op.bitrate)) + outFile.path, all.sumOf { it.durationMs })
        return listOf(outFile)
    }

    private suspend fun addAudio(op: Operation.AddAudio): List<File> {
        val f = facts()
        if (!f.hasVideo) throw ConvertException("В файле нет видео")
        val music = facts(op.music)
        if (!music.hasAudio) throw ConvertException("В выбранной музыке нет звука")
        val mix = op.mix && f.hasAudio
        val mv = num(op.musicVolume)
        val filter = if (mix) {
            "[1:a:0]volume=$mv[m];[0:a:0][m]amix=inputs=2:duration=first:dropout_transition=0:normalize=0[a]"
        } else {
            "[1:a:0]volume=$mv" + (if (op.loop) "" else ",apad") + "[a]"
        }
        job.detail = if (mix) "Смешиваю звук…" else "Заменяю звук…"
        for (ext in listOf(if (f.videoCodec in MP4_VIDEO) "mp4" else "mkv", "mkv").distinct()) {
            val outFile = out("${f.base}_music.$ext")
            val args = mutableListOf("-i", input())
            if (op.loop) args += listOf("-stream_loop", "-1")
            args += listOf("-i", saf(op.music), "-filter_complex", filter, "-map", "0:v:0", "-map", "[a]",
                "-c:v", "copy", "-c:a", "aac", "-b:a", "192k", "-shortest")
            try {
                ffmpeg(args + hevcTag(f, ext) + faststart(ext) + outFile.path, f.durationMs)
                return listOf(outFile)
            } catch (e: ConvertException) {
                if (ext == "mkv") throw e
                outFile.delete()
                job.progress = 0f
            }
        }
        throw ConvertException("Не удалось")
    }

    private suspend fun mute(): List<File> {
        val f = facts()
        if (!f.hasVideo) throw ConvertException("В файле нет видео")
        job.detail = "Убираю звук…"
        for (ext in listOf(f.ext.takeIf { it in COPY_EXTS && it !in setOf("mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "wma", "amr", "ac3", "mka") } ?: "mkv", "mkv").distinct()) {
            val outFile = out("${f.base}_nosound.$ext")
            try {
                ffmpeg(listOf("-i", input(), "-map", "0:v:0", "-c", "copy", "-an") + hevcTag(f, ext) + faststart(ext) + outFile.path, f.durationMs)
                return listOf(outFile)
            } catch (e: ConvertException) {
                if (ext == "mkv") throw e
                outFile.delete()
            }
        }
        throw ConvertException("Не удалось")
    }

    private suspend fun extractAudio(): List<File> {
        val f = facts()
        if (!f.hasAudio) throw ConvertException("В файле нет звука")
        val c = f.audioCodec
        val ext = when {
            c == "aac" || c == "alac" -> "m4a"
            c == "mp3" -> "mp3"
            c == "opus" -> "opus"
            c == "vorbis" -> "ogg"
            c == "flac" -> "flac"
            c == "ac3" -> "ac3"
            c == "eac3" -> "eac3"
            c == "amr_nb" -> "amr"
            c == "wmav1" || c == "wmav2" -> "wma"
            c == "pcm_s16le" || c == "pcm_s24le" || c == "pcm_f32le" || c == "pcm_u8" -> "wav"
            else -> "mka"
        }
        val outFile = out("${f.base}_audio.$ext")
        job.detail = "Достаю звук без перекодирования…"
        try {
            ffmpeg(listOf("-i", input(), "-map", "0:a:0", "-vn", "-c:a", "copy") + faststart(ext) + outFile.path, f.durationMs)
            return listOf(outFile)
        } catch (_: ConvertException) {
            outFile.delete()
            job.progress = 0f
        }
        return listOf(audio(f, Target.MP3, AudioOptions(bitrate = audioKbps(f)), "_audio"))
    }

    private suspend fun compress(op: Operation.Compress): List<File> {
        val f = facts()
        if (!f.hasVideo) throw ConvertException("В файле нет видео")
        val (w, h) = sizeFor(f, op.shortSide)
        val resize = w != f.width || h != f.height
        val source = f.videoBitrate.takeIf { it > 0 } ?: bitrateFor(f.width, f.height, VQuality.HIGH.bitsPerPixel)
        val pixels = (w.toLong() * h).toFloat() / max(1L, f.width.toLong() * f.height)
        val br = (source * op.factor * min(1f, pixels)).toLong().coerceIn(200_000L, 25_000_000L).toInt()
        val effects = buildList {
            if (resize) add(Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT))
            add(FORCE_ENCODE)
        }
        val outFile = out("${f.base}_small.mp4")
        job.detail = "Сжимаю…"
        return listOf(encodeMp4(editedItem(job.inputs[0], effects, false), outFile, br, f.durationMs, false) { codec ->
            listOf("-i", input(), "-map", "0:v:0") + (if (f.hasAudio) listOf("-map", "0:a:0") else emptyList()) +
                listOf("-vf", if (resize) "scale=$w:$h" else "scale=trunc(iw/2)*2:trunc(ih/2)*2") + codec +
                (if (f.hasAudio) listOf("-c:a", "aac", "-b:a", "128k") else listOf("-an"))
        })
    }

    private suspend fun rotate(op: Operation.Rotate): List<File> {
        val f = facts()
        if (!f.hasVideo) throw ConvertException("В файле нет видео")
        val transform = ScaleAndRotateTransformation.Builder()
            // Media3 turns counter-clockwise
            .setRotationDegrees(((360 - op.degrees) % 360).toFloat())
            .setScale(if (op.flipH) -1f else 1f, if (op.flipV) -1f else 1f)
            .build()
        val swapped = op.degrees == 90 || op.degrees == 270
        val br = videoBitrate(f, VQuality.ORIGINAL, f.width, f.height)
        val vf = buildList {
            when (op.degrees) {
                90 -> add("transpose=1")
                270 -> add("transpose=2")
                180 -> add("transpose=1,transpose=1")
            }
            if (op.flipH) add("hflip")
            if (op.flipV) add("vflip")
            add("scale=trunc(iw/2)*2:trunc(ih/2)*2")
        }.joinToString(",")
        val outFile = out("${f.base}_rotated.mp4")
        job.detail = if (swapped) "Поворачиваю…" else "Обрабатываю…"
        return listOf(encodeMp4(editedItem(job.inputs[0], listOf(transform, FORCE_ENCODE), false), outFile, br, f.durationMs, false) { codec ->
            listOf("-i", input(), "-map", "0:v:0") + (if (f.hasAudio) listOf("-map", "0:a:0") else emptyList()) +
                listOf("-vf", vf) + codec + (if (f.hasAudio) listOf("-c:a", "aac", "-b:a", "160k") else listOf("-an"))
        })
    }

    private suspend fun volume(op: Operation.Volume): List<File> {
        val f = facts()
        if (!f.hasAudio) throw ConvertException("В файле нет звука")
        if (!f.hasVideo) {
            return listOf(audio(f, audioTargetForExt(f.ext), AudioOptions(bitrate = audioKbps(f), volume = op.gain), "_volume"))
        }
        val filter = if (op.gain == AudioOptions.NORMALIZE) "loudnorm=I=-16:TP=-1.5:LRA=11" else "volume=${num(op.gain)}"
        val rate = if (op.gain == AudioOptions.NORMALIZE) listOf("-ar", "${f.sampleRate.takeIf { it in 8000..48000 } ?: 48000}") else emptyList()
        job.detail = if (op.gain == AudioOptions.NORMALIZE) "Выравниваю громкость…" else "Меняю громкость…"
        for (ext in listOf(if (f.videoCodec in MP4_VIDEO) "mp4" else "mkv", "mkv").distinct()) {
            val outFile = out("${f.base}_volume.$ext")
            try {
                ffmpeg(
                    listOf("-i", input(), "-map", "0:v:0", "-map", "0:a:0", "-c:v", "copy", "-af", filter) + rate +
                        listOf("-c:a", "aac", "-b:a", "192k") + hevcTag(f, ext) + faststart(ext) + outFile.path,
                    f.durationMs
                )
                return listOf(outFile)
            } catch (e: ConvertException) {
                if (ext == "mkv") throw e
                outFile.delete()
                job.progress = 0f
            }
        }
        throw ConvertException("Не удалось")
    }
}
