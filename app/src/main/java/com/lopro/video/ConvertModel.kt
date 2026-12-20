package com.lopro.video

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** What a file is (decides which picker and which options are shown). */
enum class MediaKind { VIDEO, AUDIO, IMAGE }

/** Every format the converter can make. */
enum class Target(val kind: MediaKind, val ext: String, val label: String, val hint: String) {
    MP4(MediaKind.VIDEO, "mp4", "MP4", "H.264 · открывается везде"),
    MP4_HEVC(MediaKind.VIDEO, "mp4", "MP4 H.265", "Меньше размер, тот же вид"),
    MKV(MediaKind.VIDEO, "mkv", "MKV", "Matroska"),
    WEBM(MediaKind.VIDEO, "webm", "WEBM", "VP9 + Opus, для сайтов"),
    AVI(MediaKind.VIDEO, "avi", "AVI", "Xvid + MP3, старые плееры"),
    MOV(MediaKind.VIDEO, "mov", "MOV", "QuickTime, Apple"),
    WMV(MediaKind.VIDEO, "wmv", "WMV", "Windows Media"),
    FLV(MediaKind.VIDEO, "flv", "FLV", "Flash Video"),
    MPG(MediaKind.VIDEO, "mpg", "MPG", "MPEG-2, DVD-плееры"),
    THREE_GP(MediaKind.VIDEO, "3gp", "3GP", "Простые телефоны"),
    GIF(MediaKind.VIDEO, "gif", "GIF", "Анимация из видео"),

    MP3(MediaKind.AUDIO, "mp3", "MP3", "Самый привычный"),
    M4A(MediaKind.AUDIO, "m4a", "M4A", "AAC · iPhone, Android"),
    WAV(MediaKind.AUDIO, "wav", "WAV", "Без сжатия"),
    FLAC(MediaKind.AUDIO, "flac", "FLAC", "Без потерь, меньше WAV"),
    OGG(MediaKind.AUDIO, "ogg", "OGG", "Vorbis"),
    OPUS(MediaKind.AUDIO, "opus", "OPUS", "Голос и музыка, мало весит"),
    WMA(MediaKind.AUDIO, "wma", "WMA", "Windows Media Audio"),
    AMR(MediaKind.AUDIO, "amr", "AMR", "Голос, очень мало весит"),
    AC3(MediaKind.AUDIO, "ac3", "AC3", "Dolby Digital"),
    AIFF(MediaKind.AUDIO, "aiff", "AIFF", "Без сжатия, Apple"),

    JPG(MediaKind.IMAGE, "jpg", "JPG", "Фото, мало весит"),
    PNG(MediaKind.IMAGE, "png", "PNG", "Без потерь, прозрачность"),
    WEBP(MediaKind.IMAGE, "webp", "WEBP", "Для сайтов"),
    BMP(MediaKind.IMAGE, "bmp", "BMP", "Без сжатия"),
    TIFF(MediaKind.IMAGE, "tiff", "TIFF", "Для печати"),
    ICO(MediaKind.IMAGE, "ico", "ICO", "Значок, до 256×256");

    /** Formats whose size is set by the bitrate (for them the bitrate choice is shown). */
    val lossyAudio get() = this in setOf(MP3, M4A, OGG, OPUS, WMA, AC3)
}

enum class VQuality(val label: String, val bitsPerPixel: Float) {
    ORIGINAL("Как у исходного", 0f),
    HIGH("Высокое", 0.12f),
    MEDIUM("Среднее", 0.07f),
    LOW("Низкое", 0.04f)
}

data class VideoOptions(
    val quality: VQuality = VQuality.ORIGINAL,
    /** Short side of the frame in pixels, 0 = keep. */
    val shortSide: Int = 0,
    val removeAudio: Boolean = false,
    val gifWidth: Int = 480,
    val gifFps: Int = 12,
    /** GIF length from the start, 0 = whole video. */
    val gifSeconds: Int = 10
)

data class AudioOptions(
    val bitrate: Int = 192,
    /** 0 = keep. */
    val sampleRate: Int = 0,
    /** 0 = keep, 1 = mono, 2 = stereo. */
    val channels: Int = 0,
    /** 1 = unchanged, [NORMALIZE] = even out the loudness. */
    val volume: Float = 1f
) {
    companion object {
        const val NORMALIZE = -1f
    }
}

data class ImageOptions(
    /** Long side in pixels, 0 = keep. */
    val longSide: Int = 0,
    val quality: Int = 90
)

/** One piece of work in the task list. */
sealed interface Operation {
    data class Convert(
        val target: Target,
        val video: VideoOptions = VideoOptions(),
        val audio: AudioOptions = AudioOptions(),
        val image: ImageOptions = ImageOptions()
    ) : Operation

    /** Cut out [startMs, endMs]. [exact] re-encodes for frame accuracy; otherwise copies (fast). */
    data class Trim(val startMs: Long, val endMs: Long, val exact: Boolean) : Operation

    /** Cut into pieces of [partMs] each. */
    data class Split(val partMs: Long) : Operation

    /** Several videos one after another; [shortSide] e.g. 720, [aspect] width/height (0 = like the first video). */
    data class JoinVideo(val shortSide: Int, val aspect: Float) : Operation

    data class JoinAudio(val target: Target, val bitrate: Int) : Operation

    /** Music (or any sound) on a video: replace its sound or mix with it. */
    data class AddAudio(val music: Uri, val mix: Boolean, val musicVolume: Float, val loop: Boolean) : Operation

    data object Mute : Operation

    /** The sound of a video as it is (no re-encoding). */
    data object ExtractAudio : Operation

    /** [factor] = wanted share of the original bitrate (0.3 = about 3× smaller). */
    data class Compress(val factor: Float, val shortSide: Int) : Operation

    /** [degrees] clockwise: 90, 180, 270. */
    data class Rotate(val degrees: Int, val flipH: Boolean, val flipV: Boolean) : Operation

    /** [gain] e.g. 0.5 or 2; [AudioOptions.NORMALIZE] evens out the loudness. */
    data class Volume(val gain: Float) : Operation
}

enum class JobState { WAITING, RUNNING, DONE, FAILED, CANCELLED }

/** A finished file in the gallery / music folder. */
data class SavedMedia(val uri: Uri, val name: String, val mime: String, val where: String)

class ConvertJob(
    val id: Int,
    val title: String,
    val inputs: List<Uri>,
    val names: List<String>,
    val op: Operation
) {
    var state by mutableStateOf(JobState.WAITING)
    var progress by mutableFloatStateOf(0f)
    /** Current step while running, the reason when it failed. */
    var detail by mutableStateOf("")
    val results = mutableStateListOf<SavedMedia>()

    @Volatile
    var cancelled = false

    val finished get() = state == JobState.DONE || state == JobState.FAILED || state == JobState.CANCELLED
}

/** Thrown when the user pressed "Отмена". */
class CancelledByUser : Exception("Отменено")

/** A problem we can explain to the user in plain words. */
class ConvertException(message: String) : Exception(message)
