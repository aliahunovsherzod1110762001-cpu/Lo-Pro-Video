package com.lopro.video

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Small frame previews for the timeline, loaded in the background and cached (limited, to save memory). */
object Thumbs {
    private const val MAX_FRAMES = 240
    private val cache = mutableStateMapOf<String, ImageBitmap>()
    private val order = ArrayDeque<String>()
    private val queued = HashSet<String>()
    private val main = Handler(Looper.getMainLooper())
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** Frame of [uri] near [atMs] (rounded to 2 s steps); loads in the background, null until ready. */
    fun get(context: Context, uri: Uri, atMs: Long): ImageBitmap? {
        val step = (atMs / 2000) * 2000
        val key = "$uri@$step"
        cache[key]?.let { return it }
        if (queued.add(key)) {
            val app = context.applicationContext
            worker.execute {
                // the very first frame is often black, so take one a bit later
                val bmp = thumbnail(app, uri, step + 500, height = 90) ?: thumbnail(app, uri, step, height = 90)
                main.post {
                    if (bmp == null) {
                        queued.remove(key)
                        return@post
                    }
                    cache[key] = bmp.asImageBitmap()
                    order.addLast(key)
                    while (order.size > MAX_FRAMES) {
                        val old = order.removeFirst()
                        cache.remove(old)
                        queued.remove(old)
                    }
                }
            }
        }
        return null
    }
}

private const val MAX_CONTENT_PX = 200_000f
private val RULER_HEIGHT = 22.dp
private val VIDEO_TRACK_HEIGHT = 62.dp
private val AUDIO_TRACK_HEIGHT = 44.dp
private val HANDLE_WIDTH = 16.dp

/**
 * CapCut-style timeline: the white playhead stays in the middle and the tracks scroll under it.
 * Scrolling seeks the preview; while playing, the tracks follow the playback.
 */
@Composable
fun Timeline(
    project: Project,
    positionMs: Long,
    isPlaying: Boolean,
    dpPerSecond: Float,
    onSeek: (Long) -> Unit,
    onAddMusic: () -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    // Compose can't lay out views wider than ~262 000 px, so long projects get a smaller zoom
    val maxPxPerMs = MAX_CONTENT_PX / project.durationMs.coerceAtLeast(1L)
    val pxPerMs = min(with(density) { dpPerSecond.dp.toPx() } / 1000f, maxPxPerMs)
    val effectiveDpPerSecond = with(density) { (pxPerMs * 1000f).toDp().value }
    val scroll = rememberScrollState()
    val currentPosition by rememberUpdatedState(positionMs)
    val seek by rememberUpdatedState(onSeek)
    val autoScroll = remember { BooleanArray(1) }

    // Follow the playhead while playing / after edits (unless the user is scrolling)
    LaunchedEffect(positionMs, pxPerMs, isPlaying) {
        if (!scroll.isScrollInProgress || autoScroll[0]) {
            autoScroll[0] = true
            scroll.scrollTo((positionMs * pxPerMs).roundToInt())
            autoScroll[0] = false
        }
    }
    // The user scrolls the tracks: move the playhead (seek) to what is under the centre line
    LaunchedEffect(pxPerMs) {
        snapshotFlow { scroll.value to scroll.isScrollInProgress }.collect { (value, inProgress) ->
            if (inProgress && !autoScroll[0]) {
                val ms = (value / pxPerMs).roundToLong()
                if (kotlin.math.abs(ms - currentPosition) > 15) seek(ms)
            }
        }
    }

    BoxWithConstraints(modifier.background(EditorBg)) {
        val viewportPx = constraints.maxWidth.toFloat()
        val leadPx = viewportPx / 2f
        val totalMs = project.durationMs
        val contentWidthPx = leadPx * 2 + totalMs * pxPerMs
        val contentWidthDp = with(density) { contentWidthPx.toDp() }

        Box(
            Modifier
                .fillMaxSize()
                .horizontalScroll(scroll)
        ) {
            Column(Modifier.width(contentWidthDp)) {
                Ruler(totalMs, pxPerMs, leadPx, effectiveDpPerSecond)
                Spacer(Modifier.height(4.dp))
                VideoTrack(project, pxPerMs, leadPx)
                Spacer(Modifier.height(8.dp))
                AudioTrack(project, pxPerMs, leadPx, onAddMusic)
            }
        }

        // Fixed playhead in the middle
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .width(2.dp)
                .fillMaxHeight()
                .background(Color.White)
        )
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .size(10.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(Color.White)
        )
    }
}

@Composable
private fun Ruler(totalMs: Long, pxPerMs: Float, leadPx: Float, dpPerSecond: Float) {
    val measurer = rememberTextMeasurer()
    // label every 1, 2, 5 or 10 seconds depending on zoom
    val stepSec = when {
        dpPerSecond >= 60 -> 1
        dpPerSecond >= 30 -> 2
        dpPerSecond >= 12 -> 5
        dpPerSecond >= 6 -> 10
        dpPerSecond >= 2 -> 30
        else -> 60
    }
    // small ticks only when they are far enough apart to be seen
    val tickSec = if (dpPerSecond >= 6) 1 else stepSec
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(RULER_HEIGHT)
    ) {
        val totalSec = ceil(totalMs / 1000.0).toInt() + 1
        val style = TextStyle(color = TextDim, fontSize = 10.sp)
        for (s in 0..totalSec step tickSec) {
            val x = leadPx + s * 1000 * pxPerMs
            val major = s % stepSec == 0
            drawLine(
                color = if (major) TextDim else TextDim.copy(alpha = 0.35f),
                start = Offset(x, size.height - if (major) 9f else 5f),
                end = Offset(x, size.height),
                strokeWidth = 2f
            )
            if (major) {
                drawText(measurer, formatShort(s * 1000L), topLeft = Offset(x + 4f, 0f), style = style)
            }
        }
    }
}

@Composable
private fun VideoTrack(project: Project, pxPerMs: Float, leadPx: Float) {
    val density = LocalDensity.current
    Box(
        Modifier
            .fillMaxWidth()
            .height(VIDEO_TRACK_HEIGHT)
    ) {
        var startMs = 0L
        project.videos.forEach { clip ->
            val x = leadPx + startMs * pxPerMs
            val widthDp = with(density) { (clip.lengthMs * pxPerMs).toDp() }
            VideoClipView(clip, x, widthDp, pxPerMs)
            startMs += clip.lengthMs
        }
    }
}

@Composable
private fun VideoClipView(clip: VideoClip, xPx: Float, widthDp: androidx.compose.ui.unit.Dp, pxPerMs: Float) {
    val context = LocalContext.current
    val selected = Editor.selection == Selection.Video(clip.id)
    val thumb = Thumbs.get(context, clip.uri, clip.inMs)
    val shape = RoundedCornerShape(8.dp)

    Box(
        Modifier
            .offset { IntOffset(xPx.roundToInt(), 0) }
            .width(widthDp)
            .fillMaxHeight()
            .padding(horizontal = 1.dp)
            .clip(shape)
            .background(VideoClipColor)
            .then(if (selected) Modifier.border(2.dp, Color.White, shape) else Modifier)
            .clickable { Editor.selection = if (selected) null else Selection.Video(clip.id) }
    ) {
        if (thumb != null) {
            // film strip: each tile shows the frame from its own moment of the clip
            Row(Modifier.fillMaxSize()) {
                val tileDp = VIDEO_TRACK_HEIGHT * (thumb.width.toFloat() / thumb.height).coerceIn(0.5f, 2f)
                val count = ((widthDp / tileDp).toInt() + 1).coerceIn(1, 40)
                val tileMs = with(LocalDensity.current) { tileDp.toPx() } / pxPerMs * clip.speed
                repeat(count) { i ->
                    val at = (clip.inMs + (i * tileMs).toLong()).coerceAtMost(clip.outMs - 1)
                    Image(
                        bitmap = Thumbs.get(context, clip.uri, at) ?: thumb,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .width(tileDp)
                            .fillMaxHeight()
                    )
                }
            }
        }
        // info badges
        Row(
            Modifier
                .align(Alignment.BottomStart)
                .padding(start = if (selected) HANDLE_WIDTH + 2.dp else 4.dp, bottom = 3.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Badge(formatShort(clip.lengthMs))
            if (clip.speed != 1f) Badge(formatSpeed(clip.speed))
            if (clip.effectiveVolume == 0f && clip.hasAudio) {
                Icon(
                    painterResource(R.drawable.ic_volume_off),
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier
                        .padding(start = 3.dp)
                        .size(14.dp)
                )
            }
        }

        if (selected) {
            // Left handle: trim the beginning
            TrimHandle(Modifier.align(Alignment.CenterStart), "‹", clip.id, pxPerMs) { dxPx, base ->
                val d = (dxPx / pxPerMs * base.speed).roundToLong()
                Editor.trimVideo(base.id, base.inMs + d, base.outMs)
            }
            // Right handle: trim the end
            TrimHandle(Modifier.align(Alignment.CenterEnd), "›", clip.id, pxPerMs) { dxPx, base ->
                val d = (dxPx / pxPerMs * base.speed).roundToLong()
                Editor.trimVideo(base.id, base.inMs, base.outMs + d)
            }
        }
    }
}

@Composable
private fun TrimHandle(
    modifier: Modifier,
    arrow: String,
    id: Long,
    pxPerMs: Float,
    onDrag: (dxPx: Float, base: VideoClip) -> Unit
) {
    Box(
        modifier
            .width(HANDLE_WIDTH)
            .fillMaxHeight()
            .background(Color.White)
            .pointerInput(id, pxPerMs) {
                var base: VideoClip? = null
                var acc = 0f
                detectHorizontalDragGestures(
                    onDragStart = {
                        base = Editor.video(id)
                        acc = 0f
                        Editor.beginGesture()
                    },
                    onHorizontalDrag = { change, dx ->
                        change.consume()
                        acc += dx
                        base?.let { onDrag(acc, it) }
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Text(arrow, color = Color.Black, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun AudioTrack(project: Project, pxPerMs: Float, leadPx: Float, onAddMusic: () -> Unit) {
    val density = LocalDensity.current
    Box(
        Modifier
            .fillMaxWidth()
            .height(AUDIO_TRACK_HEIGHT)
    ) {
        if (project.audios.isEmpty() && project.videos.isNotEmpty()) {
            Row(
                Modifier
                    .offset { IntOffset(leadPx.roundToInt(), 0) }
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(8.dp))
                    .background(TrackBg)
                    .clickable(onClick = onAddMusic)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(painterResource(R.drawable.ic_music), contentDescription = null, tint = TextDim, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("+ Добавить звук", color = TextDim, style = MaterialTheme.typography.labelLarge)
            }
        }
        project.audios.forEach { a ->
            val x = leadPx + a.startMs * pxPerMs
            val widthDp = with(density) { (a.lengthMs * pxPerMs).toDp() }
            AudioClipView(a, x, widthDp, pxPerMs)
        }
    }
}

@Composable
private fun AudioClipView(clip: AudioClip, xPx: Float, widthDp: androidx.compose.ui.unit.Dp, pxPerMs: Float) {
    val selected = Editor.selection == Selection.Audio(clip.id)
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier
            .offset { IntOffset(xPx.roundToInt(), 0) }
            .width(widthDp)
            .fillMaxHeight()
            .padding(horizontal = 1.dp)
            .clip(shape)
            .background(if (selected) AudioClipSelected.copy(alpha = 0.55f) else AudioClipColor)
            .then(if (selected) Modifier.border(2.dp, Color.White, shape) else Modifier)
            .clickable { Editor.selection = if (selected) null else Selection.Audio(clip.id) }
            .then(
                if (selected) {
                    // drag the whole sound left/right along the timeline
                    Modifier.pointerInput(clip.id, pxPerMs) {
                        var base: AudioClip? = null
                        var acc = 0f
                        detectHorizontalDragGestures(
                            onDragStart = {
                                base = Editor.audio(clip.id)
                                acc = 0f
                                Editor.beginGesture()
                            },
                            onHorizontalDrag = { change, dx ->
                                change.consume()
                                acc += dx
                                base?.let { Editor.moveAudio(it.id, (acc / pxPerMs).roundToLong(), it) }
                            }
                        )
                    }
                } else Modifier
            )
    ) {
        Row(
            Modifier
                .align(Alignment.CenterStart)
                .padding(start = if (selected) HANDLE_WIDTH + 4.dp else 6.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(painterResource(R.drawable.ic_music), contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(4.dp))
            Text(
                clip.name,
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (selected) {
            AudioHandle(Modifier.align(Alignment.CenterStart), "‹", clip.id, pxPerMs) { acc, base ->
                Editor.trimAudioStart(base.id, (acc / pxPerMs).roundToLong(), base)
            }
            AudioHandle(Modifier.align(Alignment.CenterEnd), "›", clip.id, pxPerMs) { acc, base ->
                Editor.trimAudioEnd(base.id, (acc / pxPerMs).roundToLong(), base)
            }
        }
    }
}

@Composable
private fun AudioHandle(
    modifier: Modifier,
    arrow: String,
    id: Long,
    pxPerMs: Float,
    onDrag: (Float, AudioClip) -> Unit
) {
    Box(
        modifier
            .width(HANDLE_WIDTH)
            .fillMaxHeight()
            .background(Color.White)
            .pointerInput(id, pxPerMs) {
                var base: AudioClip? = null
                var acc = 0f
                detectHorizontalDragGestures(
                    onDragStart = {
                        base = Editor.audio(id)
                        acc = 0f
                        Editor.beginGesture()
                    },
                    onHorizontalDrag = { change, dx ->
                        change.consume()
                        acc += dx
                        base?.let { onDrag(acc, it) }
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Text(arrow, color = Color.Black, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun Badge(text: String) {
    Text(
        text,
        color = Color.White,
        style = MaterialTheme.typography.labelSmall,
        modifier = Modifier
            .padding(end = 3.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(Color(0x99000000))
            .padding(horizontal = 4.dp, vertical = 1.dp)
    )
}

fun formatShort(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
}

fun formatPrecise(ms: Long): String {
    val t = ms.coerceAtLeast(0)
    val s = t / 1000
    return "%02d:%02d.%d".format(s / 60, s % 60, (t % 1000) / 100)
}

fun formatSpeed(s: Float): String =
    (if (s % 1f == 0f) s.toInt().toString() else s.toString().trimEnd('0').trimEnd('.')) + "×"
