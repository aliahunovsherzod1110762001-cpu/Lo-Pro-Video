package com.lopro.video

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/** Canvas (frame) format of the finished video. */
enum class Aspect(val label: String, val w: Int, val h: Int) {
    R9_16("9:16", 9, 16),
    R16_9("16:9", 16, 9),
    R1_1("1:1", 1, 1),
    R4_5("4:5", 4, 5),
    R3_4("3:4", 3, 4),
    ORIGINAL("Оригинал", 0, 0)
}

/** Colour look applied to the whole video. */
enum class FilterPreset(val label: String) {
    NONE("Нет"),
    VIVID("Яркий"),
    WARM("Тёплый"),
    COOL("Холодный"),
    SEPIA("Ретро"),
    BW("Ч/Б"),
    INVERT("Негатив")
}

/** Manual colour corrections, each in -1..1 (0 = unchanged). */
data class Adjust(val brightness: Float = 0f, val contrast: Float = 0f, val saturation: Float = 0f) {
    val isDefault get() = brightness == 0f && contrast == 0f && saturation == 0f
}

/** A piece of a video file on the main (video) track. Times are in the source file, in ms. */
data class VideoClip(
    val id: Long,
    val uri: Uri,
    val name: String,
    val sourceMs: Long,
    val width: Int,
    val height: Int,
    val hasAudio: Boolean,
    val inMs: Long,
    val outMs: Long,
    val speed: Float = 1f,
    val volume: Float = 1f,
    /** The clip's own sound was moved to the audio track ("Извлечь звук"). */
    val audioDetached: Boolean = false
) {
    /** How long the clip lasts on the timeline (after speed change). */
    val lengthMs: Long get() = ((outMs - inMs) / speed).roundToLong().coerceAtLeast(1)
    val effectiveVolume: Float get() = if (audioDetached) 0f else volume
}

/** A piece of an audio (or video) file on the audio track, placed freely at [startMs] on the timeline. */
data class AudioClip(
    val id: Long,
    val uri: Uri,
    val name: String,
    val sourceMs: Long,
    val sourceHasVideo: Boolean,
    val inMs: Long,
    val outMs: Long,
    val startMs: Long,
    val volume: Float = 1f
) {
    val lengthMs: Long get() = (outMs - inMs).coerceAtLeast(1)
    val endMs: Long get() = startMs + lengthMs
}

data class Project(
    val videos: List<VideoClip> = emptyList(),
    val audios: List<AudioClip> = emptyList(),
    val aspect: Aspect = Aspect.R9_16,
    /** true = fill the frame (crop edges), false = fit inside the frame (black bars). */
    val fill: Boolean = false,
    val filter: FilterPreset = FilterPreset.NONE,
    val adjust: Adjust = Adjust()
) {
    val durationMs: Long get() = videos.sumOf { it.lengthMs }

    fun clipStartMs(index: Int): Long = videos.take(index).sumOf { it.lengthMs }

    /** Output size with the short side = [shortSide] px, rounded to even numbers for the encoder. */
    fun canvasSize(shortSide: Int): Pair<Int, Int> {
        var w = aspect.w
        var h = aspect.h
        if (aspect == Aspect.ORIGINAL) {
            val first = videos.firstOrNull()
            w = first?.width?.takeIf { it > 0 } ?: 9
            h = first?.height?.takeIf { it > 0 } ?: 16
        }
        val (outW, outH) = if (w <= h) {
            shortSide to (shortSide.toLong() * h / w).toInt()
        } else {
            (shortSide.toLong() * w / h).toInt() to shortSide
        }
        return (outW / 2 * 2) to (outH / 2 * 2)
    }

    val canvasRatio: Float
        get() {
            val (w, h) = canvasSize(1080)
            return w.toFloat() / h
        }
}

/** Result of reading a media file's basic info. */
data class Probe(
    val uri: Uri,
    val name: String,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val hasVideo: Boolean,
    val hasAudio: Boolean
)

sealed interface Selection {
    data class Video(val id: Long) : Selection
    data class Audio(val id: Long) : Selection
}

/**
 * The editing session: current project, selection and undo/redo history.
 * Every edit makes a new immutable [Project], so undo is just going back to the previous one.
 */
object Editor {
    private const val MIN_CLIP_MS = 300L
    private const val HISTORY = 60

    var project by mutableStateOf(Project())
        private set
    var selection by mutableStateOf<Selection?>(null)
    var message by mutableStateOf<String?>(null)

    private val undoStack = ArrayDeque<Project>()
    private val redoStack = ArrayDeque<Project>()
    var canUndo by mutableStateOf(false)
        private set
    var canRedo by mutableStateOf(false)
        private set

    private var nextId = 1L
    private fun newId() = nextId++

    // ---------------- history ----------------

    /** Applies an edit and remembers the previous state for undo. */
    fun edit(change: (Project) -> Project) {
        val before = project
        val after = change(before)
        if (after == before) return
        undoStack.addLast(before)
        if (undoStack.size > HISTORY) undoStack.removeFirst()
        redoStack.clear()
        project = after
        refreshFlags()
    }

    /** Starts a continuous gesture (dragging a handle): one undo step for the whole drag. */
    fun beginGesture() {
        undoStack.addLast(project)
        if (undoStack.size > HISTORY) undoStack.removeFirst()
        redoStack.clear()
        refreshFlags()
    }

    /** Updates during a gesture without adding undo steps. */
    fun gestureUpdate(change: (Project) -> Project) {
        project = change(project)
    }

    fun undo() {
        val prev = undoStack.removeLastOrNull() ?: return
        redoStack.addLast(project)
        project = prev
        fixSelection()
        refreshFlags()
    }

    fun redo() {
        val next = redoStack.removeLastOrNull() ?: return
        undoStack.addLast(project)
        project = next
        fixSelection()
        refreshFlags()
    }

    private fun refreshFlags() {
        canUndo = undoStack.isNotEmpty()
        canRedo = redoStack.isNotEmpty()
    }

    private fun fixSelection() {
        val s = selection
        if (s is Selection.Video && project.videos.none { it.id == s.id }) selection = null
        if (s is Selection.Audio && project.audios.none { it.id == s.id }) selection = null
    }

    // ---------------- adding media ----------------

    fun addVideos(probes: List<Probe>) {
        val clips = probes.filter { it.hasVideo && it.durationMs > 0 }.map {
            VideoClip(
                id = newId(), uri = it.uri, name = it.name, sourceMs = it.durationMs,
                width = it.width, height = it.height, hasAudio = it.hasAudio,
                inMs = 0, outMs = it.durationMs
            )
        }
        if (clips.isEmpty()) {
            message = "Не удалось открыть видео"
            return
        }
        edit { it.copy(videos = it.videos + clips) }
    }

    /** Adds music/sound at [atMs] (or after the sound already there). */
    fun addAudio(probe: Probe, atMs: Long) {
        if (!probe.hasAudio || probe.durationMs <= 0) {
            message = "В этом файле нет звука"
            return
        }
        val start = freeSpotFrom(project.audios, atMs)
        val clip = AudioClip(
            id = newId(), uri = probe.uri, name = probe.name, sourceMs = probe.durationMs,
            sourceHasVideo = probe.hasVideo, inMs = 0, outMs = probe.durationMs, startMs = start
        )
        // don't run into the next sound on the track
        val next = project.audios.filter { it.startMs >= start }.minByOrNull { it.startMs }
        val fitted = if (next != null && clip.endMs > next.startMs) {
            clip.copy(outMs = clip.inMs + (next.startMs - start))
        } else clip
        if (fitted.lengthMs < MIN_CLIP_MS) {
            message = "Здесь нет места на звуковой дорожке"
            return
        }
        edit { it.copy(audios = it.audios + fitted) }
        selection = Selection.Audio(fitted.id)
    }

    private fun freeSpotFrom(audios: List<AudioClip>, atMs: Long): Long {
        var t = max(0, atMs)
        for (a in audios.sortedBy { it.startMs }) {
            if (t >= a.startMs && t < a.endMs) t = a.endMs
        }
        return t
    }

    // ---------------- video clip operations ----------------

    fun video(id: Long) = project.videos.firstOrNull { it.id == id }
    fun audio(id: Long) = project.audios.firstOrNull { it.id == id }

    fun splitAt(timelineMs: Long) {
        when (val s = selection) {
            is Selection.Video -> splitVideo(s.id, timelineMs)
            is Selection.Audio -> splitAudio(s.id, timelineMs)
            null -> {
                // nothing selected: split the video clip under the playhead
                val i = videoIndexAt(timelineMs) ?: return
                splitVideo(project.videos[i].id, timelineMs)
            }
        }
    }

    fun videoIndexAt(timelineMs: Long): Int? {
        var t = 0L
        project.videos.forEachIndexed { i, c ->
            if (timelineMs < t + c.lengthMs) return i
            t += c.lengthMs
        }
        return null
    }

    private fun splitVideo(id: Long, timelineMs: Long) {
        val i = project.videos.indexOfFirst { it.id == id }
        if (i < 0) return
        val c = project.videos[i]
        val local = timelineMs - project.clipStartMs(i)
        if (local < MIN_CLIP_MS || local > c.lengthMs - MIN_CLIP_MS) {
            message = "Поставьте курсор внутрь клипа, чтобы разрезать"
            return
        }
        val cut = c.inMs + (local * c.speed).roundToLong()
        val a = c.copy(outMs = cut)
        val b = c.copy(id = newId(), inMs = cut)
        edit { p -> p.copy(videos = p.videos.toMutableList().apply { set(i, a); add(i + 1, b) }) }
        selection = Selection.Video(b.id)
    }

    private fun splitAudio(id: Long, timelineMs: Long) {
        val c = audio(id) ?: return
        val local = timelineMs - c.startMs
        if (local < MIN_CLIP_MS || local > c.lengthMs - MIN_CLIP_MS) {
            message = "Поставьте курсор внутрь звука, чтобы разрезать"
            return
        }
        val a = c.copy(outMs = c.inMs + local)
        val b = c.copy(id = newId(), inMs = c.inMs + local, startMs = c.startMs + local)
        edit { p -> p.copy(audios = p.audios.filter { it.id != id } + a + b) }
        selection = Selection.Audio(b.id)
    }

    fun deleteSelected() {
        when (val s = selection) {
            is Selection.Video -> edit { p -> p.copy(videos = p.videos.filter { it.id != s.id }) }
            is Selection.Audio -> edit { p -> p.copy(audios = p.audios.filter { it.id != s.id }) }
            null -> return
        }
        selection = null
    }

    fun duplicateSelectedVideo() {
        val s = selection as? Selection.Video ?: return
        val i = project.videos.indexOfFirst { it.id == s.id }
        if (i < 0) return
        val copy = project.videos[i].copy(id = newId())
        edit { p -> p.copy(videos = p.videos.toMutableList().apply { add(i + 1, copy) }) }
        selection = Selection.Video(copy.id)
    }

    fun moveSelectedVideo(delta: Int) {
        val s = selection as? Selection.Video ?: return
        val i = project.videos.indexOfFirst { it.id == s.id }
        val j = i + delta
        if (i < 0 || j !in project.videos.indices) return
        edit { p -> p.copy(videos = p.videos.toMutableList().apply { add(j, removeAt(i)) }) }
    }

    fun setSpeed(id: Long, speed: Float) {
        edit { p -> p.copy(videos = p.videos.map { if (it.id == id) it.copy(speed = speed) else it }) }
    }

    fun setVolume(sel: Selection, volume: Float) {
        when (sel) {
            is Selection.Video -> edit { p ->
                p.copy(videos = p.videos.map { if (it.id == sel.id) it.copy(volume = volume) else it })
            }
            is Selection.Audio -> edit { p ->
                p.copy(audios = p.audios.map { if (it.id == sel.id) it.copy(volume = volume) else it })
            }
        }
    }

    /** "Извлечь звук": moves the clip's sound to the audio track where it can be trimmed/moved on its own. */
    fun detachAudio(id: Long) {
        val i = project.videos.indexOfFirst { it.id == id }
        if (i < 0) return
        val c = project.videos[i]
        when {
            !c.hasAudio -> { message = "В этом клипе нет звука"; return }
            c.audioDetached -> { message = "Звук уже отделён"; return }
            c.speed != 1f -> { message = "Сначала верните скорость 1×"; return }
        }
        val start = project.clipStartMs(i)
        val end = start + c.lengthMs
        if (project.audios.any { it.startMs < end && it.endMs > start }) {
            message = "На звуковой дорожке в этом месте уже есть звук"
            return
        }
        val a = AudioClip(
            id = newId(), uri = c.uri, name = c.name, sourceMs = c.sourceMs, sourceHasVideo = true,
            inMs = c.inMs, outMs = c.outMs, startMs = start, volume = c.volume
        )
        edit { p ->
            p.copy(
                videos = p.videos.map { if (it.id == id) it.copy(audioDetached = true) else it },
                audios = p.audios + a
            )
        }
        selection = Selection.Audio(a.id)
        message = "Звук отделён — теперь его можно двигать и обрезать отдельно"
    }

    // ---------------- trimming / moving (used by drag gestures) ----------------

    fun trimVideo(id: Long, newIn: Long, newOut: Long) = gestureUpdate { p ->
        p.copy(videos = p.videos.map { c ->
            if (c.id != id) c else {
                val inMs = newIn.coerceIn(0, c.outMs - MIN_CLIP_MS)
                val outMs = newOut.coerceIn(inMs + MIN_CLIP_MS, c.sourceMs)
                c.copy(inMs = inMs, outMs = outMs)
            }
        })
    }

    /** Left edge of a sound: changes where it starts in the file and on the timeline together. */
    fun trimAudioStart(id: Long, deltaMs: Long, base: AudioClip) = gestureUpdate { p ->
        val prevEnd = p.audios.filter { it.id != id && it.endMs <= base.startMs }.maxOfOrNull { it.endMs } ?: 0L
        var d = deltaMs
        d = max(d, -base.inMs)                       // can't go before the file start
        d = max(d, prevEnd - base.startMs)           // can't run into the previous sound
        d = min(d, base.lengthMs - MIN_CLIP_MS)      // keep a minimum length
        p.copy(audios = p.audios.map {
            if (it.id == id) it.copy(inMs = base.inMs + d, startMs = base.startMs + d) else it
        })
    }

    fun trimAudioEnd(id: Long, deltaMs: Long, base: AudioClip) = gestureUpdate { p ->
        val nextStart = p.audios.filter { it.id != id && it.startMs >= base.endMs }.minOfOrNull { it.startMs }
        var out = base.outMs + deltaMs
        out = out.coerceIn(base.inMs + MIN_CLIP_MS, base.sourceMs)
        if (nextStart != null) out = min(out, base.inMs + (nextStart - base.startMs))
        p.copy(audios = p.audios.map { if (it.id == id) it.copy(outMs = out) else it })
    }

    fun moveAudio(id: Long, deltaMs: Long, base: AudioClip) = gestureUpdate { p ->
        val others = p.audios.filter { it.id != id }
        val prevEnd = others.filter { it.endMs <= base.startMs }.maxOfOrNull { it.endMs } ?: 0L
        val nextStart = others.filter { it.startMs >= base.endMs }.minOfOrNull { it.startMs } ?: Long.MAX_VALUE
        val start = (base.startMs + deltaMs).coerceIn(prevEnd, max(prevEnd, nextStart - base.lengthMs))
        p.copy(audios = p.audios.map { if (it.id == id) it.copy(startMs = start) else it })
    }

    // ---------------- whole-project settings ----------------

    fun setAspect(a: Aspect) = edit { it.copy(aspect = a) }
    fun setFill(fill: Boolean) = edit { it.copy(fill = fill) }
    fun setFilter(f: FilterPreset) = edit { it.copy(filter = f) }
    fun setAdjust(a: Adjust) = edit { it.copy(adjust = a) }

    fun clear() {
        undoStack.clear()
        redoStack.clear()
        project = Project()
        selection = null
        refreshFlags()
    }

    /** Starts an empty project; the old one can still be brought back with Undo. */
    fun newProject() {
        selection = null
        edit { Project() }
    }

    /** Opens a saved project (after the app was restarted). */
    fun restore(saved: Project) {
        undoStack.clear()
        redoStack.clear()
        selection = null
        project = saved
        val maxId = (saved.videos.map { it.id } + saved.audios.map { it.id }).maxOrNull() ?: 0L
        nextId = maxId + 1
        refreshFlags()
    }
}
