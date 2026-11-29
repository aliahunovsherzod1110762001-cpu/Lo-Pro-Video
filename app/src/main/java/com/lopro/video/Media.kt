@file:OptIn(UnstableApi::class, ExperimentalApi::class)

package com.lopro.video

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.SpeedParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Brightness
import androidx.media3.effect.Contrast
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbAdjustment
import androidx.media3.effect.RgbFilter
import androidx.media3.effect.RgbMatrix
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import java.io.File
import java.io.IOException
import kotlin.math.max
import kotlin.math.min

/** Reads duration, size and tracks of a picked file. */
fun probe(context: Context, uri: Uri): Probe? {
    val r = MediaMetadataRetriever()
    return try {
        r.setDataSource(context, uri)
        val duration = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        val hasVideo = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
        val hasAudio = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
        var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
        var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        val rotation = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        if (rotation == 90 || rotation == 270) w = h.also { h = w }
        Probe(uri, displayName(context, uri), duration, w, h, hasVideo, hasAudio)
    } catch (_: Exception) {
        null
    } finally {
        try {
            r.release()
        } catch (_: Exception) {
        }
    }
}

fun displayName(context: Context, uri: Uri): String = try {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }
} catch (_: Exception) {
    null
} ?: uri.lastPathSegment ?: "Файл"

/** A small frame from the clip for the timeline. */
fun thumbnail(context: Context, uri: Uri, atMs: Long, height: Int = 120): Bitmap? {
    val r = MediaMetadataRetriever()
    return try {
        r.setDataSource(context, uri)
        val frame = r.getFrameAtTime(atMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
        val w = max(1, frame.width * height / max(1, frame.height))
        Bitmap.createScaledBitmap(frame, w, height, true).also { if (it != frame) frame.recycle() }
    } catch (_: Exception) {
        null
    } finally {
        try {
            r.release()
        } catch (_: Exception) {
        }
    }
}

private class ConstantSpeed(private val speed: Float) : SpeedProvider {
    override fun getSpeed(timeUs: Long): Float = speed
    override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
}

/** Sepia ("Ретро") as a 4x4 colour matrix, column-major as OpenGL expects. */
private val SEPIA = floatArrayOf(
    0.393f, 0.349f, 0.272f, 0f,
    0.769f, 0.686f, 0.534f, 0f,
    0.189f, 0.168f, 0.131f, 0f,
    0f, 0f, 0f, 1f
)

private fun filterEffects(p: Project): List<Effect> = buildList {
    when (p.filter) {
        FilterPreset.NONE -> Unit
        FilterPreset.VIVID -> {
            add(HslAdjustment.Builder().adjustSaturation(35f).build())
            add(Contrast(0.12f))
        }
        FilterPreset.WARM -> add(RgbAdjustment.Builder().setRedScale(1.12f).setGreenScale(1.03f).setBlueScale(0.86f).build())
        FilterPreset.COOL -> add(RgbAdjustment.Builder().setRedScale(0.88f).setGreenScale(1.0f).setBlueScale(1.14f).build())
        FilterPreset.SEPIA -> add(object : RgbMatrix {
            override fun getMatrix(presentationTimeUs: Long, useHdr: Boolean): FloatArray = SEPIA
        })
        FilterPreset.BW -> add(RgbFilter.createGrayscaleFilter())
        FilterPreset.INVERT -> add(RgbFilter.createInvertedFilter())
    }
    val a = p.adjust
    if (a.brightness != 0f) add(Brightness(a.brightness.coerceIn(-1f, 1f)))
    if (a.contrast != 0f) add(Contrast(a.contrast.coerceIn(-1f, 1f)))
    if (a.saturation != 0f) add(HslAdjustment.Builder().adjustSaturation(a.saturation.coerceIn(-1f, 1f) * 100f).build())
}

/** Volume change for one clip; nothing when the volume is unchanged. */
private fun volumeProcessors(volume: Float): List<AudioProcessor> {
    if (volume == 1f) return emptyList()
    val mixer = ChannelMixingAudioProcessor()
    mixer.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(1, 1).scaleBy(volume))
    mixer.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(2, 2).scaleBy(volume))
    for (channels in 3..6) {
        mixer.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantPower(channels, 2).scaleBy(volume))
    }
    return listOf(mixer)
}

private fun clipped(uri: Uri, inMs: Long, outMs: Long): MediaItem =
    MediaItem.Builder()
        .setUri(uri)
        .setClippingConfiguration(
            MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(inMs)
                .setEndPositionMs(outMs)
                .build()
        )
        .build()

/**
 * Turns the project into a Media3 [Composition]: the main video track (with its own sound)
 * plus one audio track built from the sounds and the silent gaps between them.
 * The same composition is used for the live preview and for export, so they always match.
 */
fun buildComposition(p: Project, shortSide: Int): Composition? {
    if (p.videos.isEmpty()) return null
    val (w, h) = p.canvasSize(shortSide)
    val layout = if (p.fill) Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP else Presentation.LAYOUT_SCALE_TO_FIT
    val videoEffects: List<Effect> = filterEffects(p) + Presentation.createForWidthAndHeight(w, h, layout)

    val videoItems = p.videos.map { c ->
        EditedMediaItem.Builder(clipped(c.uri, c.inMs, c.outMs))
            .setDurationUs(c.sourceMs * 1000)
            .setEffects(Effects(volumeProcessors(c.effectiveVolume), videoEffects))
            .apply {
                if (c.speed != 1f) setSpeed(SpeedParameters(ConstantSpeed(c.speed), /* shouldMaintainPitch= */ true))
            }
            .build()
    }
    val sequences = mutableListOf(
        EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO))
            .addItems(videoItems)
            .build()
    )

    // Audio track: sounds placed on the timeline, silence in between, cut at the end of the video.
    val total = p.durationMs
    val audios = p.audios.sortedBy { it.startMs }.filter { it.startMs < total }
    if (audios.isNotEmpty()) {
        val b = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
        var cursor = 0L
        for (a in audios) {
            val start = max(a.startMs, cursor)
            if (start >= total) break
            val skip = start - a.startMs
            val length = min(a.lengthMs - skip, total - start)
            if (length < 50) continue
            if (start > cursor) b.addGap((start - cursor) * 1000)
            val inMs = a.inMs + skip
            b.addItem(
                EditedMediaItem.Builder(clipped(a.uri, inMs, inMs + length))
                    .setDurationUs(a.sourceMs * 1000)
                    .setRemoveVideo(a.sourceHasVideo)
                    .setEffects(Effects(volumeProcessors(a.volume), emptyList()))
                    .build()
            )
            cursor = start + length
        }
        if (cursor > 0) {
            if (cursor < total) b.addGap((total - cursor) * 1000)
            sequences += b.build()
        }
    }
    return Composition.Builder(sequences).build()
}

/** Copies the exported file into the phone's Movies/Lo Pro Video folder (visible in the gallery). */
fun saveToGallery(context: Context, file: File): Pair<Uri, String> {
    val name = file.name
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Lo Pro Video")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Не удалось сохранить видео")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("Не удалось открыть файл")
            out.use { o -> file.inputStream().use { it.copyTo(o) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        file.delete()
        return uri to "Фильмы/Lo Pro Video/$name"
    } else {
        // Android 8-9: keep it in the app's own Movies folder (no storage permission needed)
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "Lo Pro Video").apply { mkdirs() }
        val dest = File(dir, name)
        file.copyTo(dest, overwrite = true)
        file.delete()
        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", dest)
        return uri to dest.absolutePath
    }
}
