@file:OptIn(UnstableApi::class, ExperimentalApi::class, ExperimentalMaterial3Api::class)

package com.lopro.video

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.CompositionPlayer
import androidx.media3.ui.compose.PlayerSurface
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlin.concurrent.thread
import kotlin.math.max

/** Which bottom panel is open. */
private enum class Panel { NONE, SPEED, VOLUME, FILTERS, FORMAT, EXPORT, ABOUT }

class MainActivity : ComponentActivity() {

    /** Live preview player. Re-created after an error, and released while exporting. */
    private var player by mutableStateOf<CompositionPlayer?>(null)
    private var playerGeneration by mutableIntStateOf(0)
    private var playWhenPrepared = false
    private var retriedProject: Project? = null
    private var isPlaying by mutableStateOf(false)
    /** The user pressed play (the player may still be loading); drives the play/pause button. */
    private var wantPlay by mutableStateOf(false)
    private var positionMs by mutableLongStateOf(0L)
    private val main = Handler(Looper.getMainLooper())

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(playing: Boolean) {
            isPlaying = playing
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            wantPlay = playWhenReady
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_ENDED) {
                isPlaying = false
                wantPlay = false
                positionMs = Editor.project.durationMs
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            // after an error the player can't play any more: throw it away.
            // The first time for this project a new player is made right away (decoders are often
            // just busy for a moment); if that fails too, the user sees the error and can press play.
            val project = Editor.project
            if (retriedProject !== project) {
                retriedProject = project
                main.postDelayed({
                    playWhenPrepared = wantPlay
                    releasePlayer()
                    playerGeneration++
                }, 700)
            } else {
                Editor.message = "Ошибка предпросмотра: " + (error.message ?: error.errorCodeName)
                main.post { releasePlayer() }
            }
        }
    }

    private fun createPlayer(): CompositionPlayer =
        CompositionPlayer.Builder(this).build().also { it.addListener(playerListener) }

    private fun releasePlayer() {
        player?.let {
            it.removeListener(playerListener)
            it.release()
        }
        player = null
        isPlaying = false
        wantPlay = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        player = createPlayer()
        if (Editor.project.videos.isEmpty() && Editor.project.audios.isEmpty()) {
            // a fresh start of the app: bring back the unfinished project, then add a shared video (if any)
            val shared = if (savedInstanceState == null) intent else null
            thread {
                val saved = ProjectStore.load(this)?.let { ProjectStore.withoutMissingFiles(this, it) }
                main.post {
                    if (saved != null && Editor.project.videos.isEmpty() && Editor.project.audios.isEmpty()) {
                        Editor.restore(saved.first)
                        if (saved.second > 0) Editor.message = "Некоторые файлы проекта больше недоступны и убраны"
                    }
                    handleShare(shared)
                }
            }
        } else if (savedInstanceState == null) {
            handleShare(intent)
        }
        setContent {
            AppTheme {
                Surface(Modifier.fillMaxSize(), color = EditorBg) {
                    EditorScreen()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    /** A video shared into the app from the gallery etc. is added to the timeline. */
    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val uri: Uri? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        uri?.let { addVideos(listOf(it)) }
    }

    override fun onStop() {
        super.onStop()
        player?.pause()
        val p = Editor.project
        thread { ProjectStore.save(this, p) }
    }

    override fun onDestroy() {
        super.onDestroy()
        releasePlayer()
    }

    private fun addVideos(uris: List<Uri>) {
        if (uris.isEmpty()) return
        uris.forEach { keepAccess(it) }
        thread {
            val probes = uris.mapNotNull { probe(this, it) }
            main.post { Editor.addVideos(probes) }
        }
    }

    private fun addAudio(uri: Uri) {
        keepAccess(uri)
        val at = positionMs
        thread {
            val p = probe(this, uri)
            main.post {
                if (p == null) Editor.message = "Не удалось открыть файл" else Editor.addAudio(p, at)
            }
        }
    }

    private fun keepAccess(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
        }
    }

    private fun seekTo(ms: Long) {
        val clamped = ms.coerceIn(0, max(0, Editor.project.durationMs - 1))
        positionMs = clamped
        player?.let { p ->
            if (p.playWhenReady) p.pause()
            p.seekTo(clamped)
        }
    }

    private fun togglePlay() {
        if (Editor.project.videos.isEmpty()) return
        val p = player
        if (p == null) {
            // the preview player was reset: make a new one and start playing when it's ready
            playWhenPrepared = true
            wantPlay = true
            playerGeneration++
            return
        }
        if (p.playWhenReady && p.playbackState != Player.STATE_ENDED) {
            p.pause()
        } else {
            if (positionMs >= Editor.project.durationMs - 50) seekTo(0)
            p.play()
        }
    }

    @Composable
    private fun EditorScreen() {
        val context = LocalContext.current
        val project = Editor.project
        var panel by remember { mutableStateOf(Panel.NONE) }
        var dpPerSecond by remember { mutableFloatStateOf(48f) }

        val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            addVideos(uris)
        }
        val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) addAudio(uri)
        }
        val pickVideo = { videoPicker.launch(arrayOf("video/*")) }
        val pickAudio = { audioPicker.launch(arrayOf("audio/*", "video/*")) }

        val exporting = Exporter.state == Exporter.State.RUNNING
        // Keep the screen on while saving, so the phone doesn't fall asleep in the middle
        val view = LocalView.current
        DisposableEffect(exporting) {
            view.keepScreenOn = exporting
            onDispose { view.keepScreenOn = false }
        }
        // Rebuild the live preview shortly after every edit.
        // While exporting, the preview is stopped so the export gets all the phone's video decoders.
        val shownRatio = remember { FloatArray(1) }
        LaunchedEffect(project, exporting, playerGeneration) {
            if (exporting) {
                releasePlayer()
                return@LaunchedEffect
            }
            delay(180)
            val composition = buildComposition(project, 480)
            if (composition == null) {
                player?.stop()
                positionMs = 0
                return@LaunchedEffect
            }
            val p = player ?: createPlayer().also { player = it }
            val wasPlaying = (wantPlay && p.playbackState != Player.STATE_ENDED) || playWhenPrepared
            playWhenPrepared = false
            val pos = positionMs.coerceIn(0, max(0, project.durationMs - 1))
            try {
                p.setComposition(composition, pos)
                p.prepare()
                if (wasPlaying) p.play() else if (p.playWhenReady) p.pause()
            } catch (e: Exception) {
                Editor.message = "Не удалось показать превью: ${e.message}"
                releasePlayer()
                return@LaunchedEffect
            }
            if (project.canvasRatio != shownRatio[0]) {
                // the preview box changed shape: once it has its new size, draw the frame again
                shownRatio[0] = project.canvasRatio
                delay(400)
                if (player === p && !p.isPlaying) p.seekTo(p.currentPosition)
            }
        }
        // Save the project a moment after each edit, so nothing is lost if the app is closed
        LaunchedEffect(project) {
            delay(800)
            withContext(Dispatchers.IO) { ProjectStore.save(context, project) }
        }
        // Move the playhead while playing
        LaunchedEffect(isPlaying) {
            while (isPlaying) {
                player?.let { positionMs = it.currentPosition }
                delay(33)
            }
        }
        // Short messages disappear by themselves
        LaunchedEffect(Editor.message) {
            if (Editor.message != null) {
                delay(2600)
                Editor.message = null
            }
        }

        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            TopBar(
                onExport = { if (project.videos.isNotEmpty()) panel = Panel.EXPORT },
                onAbout = { panel = Panel.ABOUT }
            )

            // ---- Preview ----
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                if (project.videos.isEmpty()) {
                    EmptyState(onAdd = pickVideo)
                } else {
                    Box(
                        Modifier
                            .aspectRatio(project.canvasRatio)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color.Black)
                            .clickable { togglePlay() }
                    ) {
                        PlayerSurface(player = player, modifier = Modifier.fillMaxSize())
                    }
                }
                Editor.message?.let { msg ->
                    Text(
                        msg,
                        color = Color.White,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 8.dp, start = 16.dp, end = 16.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xE6221F2E))
                            .padding(horizontal = 14.dp, vertical = 10.dp)
                    )
                }
            }

            // ---- Transport: time, play, zoom ----
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    formatPrecise(positionMs) + " / " + formatPrecise(project.durationMs),
                    color = TextDim,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f)
                )
                Box(
                    Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(BrandGradient)
                        .clickable { togglePlay() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painterResource(if (wantPlay) R.drawable.ic_pause else R.drawable.ic_play),
                        contentDescription = if (wantPlay) "Пауза" else "Играть",
                        tint = Color.White
                    )
                }
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End) {
                    IconButton(onClick = { dpPerSecond = (dpPerSecond / 1.5f).coerceAtLeast(6f) }) {
                        Icon(painterResource(R.drawable.ic_remove), contentDescription = "Уменьшить", tint = TextDim)
                    }
                    IconButton(onClick = { dpPerSecond = (dpPerSecond * 1.5f).coerceAtMost(240f) }) {
                        Icon(painterResource(R.drawable.ic_add), contentDescription = "Увеличить", tint = TextDim)
                    }
                }
            }

            // ---- Timeline ----
            Timeline(
                project = project,
                positionMs = positionMs,
                isPlaying = isPlaying,
                dpPerSecond = dpPerSecond,
                onSeek = { seekTo(it) },
                onAddMusic = pickAudio,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(150.dp)
            )

            // ---- Tools ----
            Toolbar(
                onAddVideo = pickVideo,
                onAddMusic = pickAudio,
                onPanel = { panel = it }
            )
        }

        when (panel) {
            Panel.SPEED -> SpeedSheet { panel = Panel.NONE }
            Panel.VOLUME -> VolumeSheet { panel = Panel.NONE }
            Panel.FILTERS -> FilterSheet { panel = Panel.NONE }
            Panel.FORMAT -> FormatSheet { panel = Panel.NONE }
            Panel.EXPORT -> ExportSheet(context) { panel = Panel.NONE }
            Panel.ABOUT -> AboutSheet { panel = Panel.NONE }
            Panel.NONE -> Unit
        }
    }

    @Composable
    private fun TopBar(onExport: () -> Unit, onAbout: () -> Unit) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "Lo Pro Video",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onAbout) {
                Icon(painterResource(R.drawable.ic_info), contentDescription = "О программе", tint = Color.White)
            }
            IconButton(onClick = { Editor.undo() }, enabled = Editor.canUndo) {
                Icon(painterResource(R.drawable.ic_undo), contentDescription = "Отменить", tint = if (Editor.canUndo) Color.White else Color(0x44FFFFFF))
            }
            IconButton(onClick = { Editor.redo() }, enabled = Editor.canRedo) {
                Icon(painterResource(R.drawable.ic_redo), contentDescription = "Повторить", tint = if (Editor.canRedo) Color.White else Color(0x44FFFFFF))
            }
            Spacer(Modifier.width(6.dp))
            val enabled = Editor.project.videos.isNotEmpty()
            Row(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (enabled) BrandGradient else SolidColor(TrackBg))
                    .clickable(enabled = enabled, onClick = onExport)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(painterResource(R.drawable.ic_export), contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Экспорт", color = Color.White, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            }
        }
    }

    @Composable
    private fun EmptyState(onAdd: () -> Unit) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                Modifier
                    .size(96.dp)
                    .clip(RoundedCornerShape(28.dp))
                    .background(BrandGradient)
                    .clickable(onClick = onAdd),
                contentAlignment = Alignment.Center
            ) {
                Icon(painterResource(R.drawable.ic_add), contentDescription = null, tint = Color.White, modifier = Modifier.size(44.dp))
            }
            Spacer(Modifier.height(16.dp))
            Text("Новый проект", style = MaterialTheme.typography.titleLarge, color = Color.White, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(
                "Добавьте одно или несколько видео, чтобы начать монтаж",
                style = MaterialTheme.typography.bodyMedium,
                color = TextDim,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 32.dp)
            )
            Spacer(Modifier.height(28.dp))
            Row(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .border(1.dp, Color(0xFF3A3650), RoundedCornerShape(50))
                    .clickable { openConverter() }
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(painterResource(R.drawable.ic_convert), contentDescription = null, tint = BrandPink, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("Конвертер форматов", color = Color.White, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "MP4, MP3, AVI, MKV, GIF, WAV, JPG и другие · обрезка, склейка, сжатие",
                style = MaterialTheme.typography.bodySmall,
                color = TextDim,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 32.dp)
            )
        }
    }

    /** Bottom tools: change depending on what is selected on the timeline. */
    @Composable
    private fun Toolbar(onAddVideo: () -> Unit, onAddMusic: () -> Unit, onPanel: (Panel) -> Unit) {
        val sel = Editor.selection
        val hasVideo = Editor.project.videos.isNotEmpty()
        Row(
            Modifier
                .fillMaxWidth()
                .background(PanelBg)
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (sel != null) {
                // close the selection
                Box(
                    Modifier
                        .padding(start = 8.dp)
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(TrackBg)
                        .clickable { Editor.selection = null },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(painterResource(R.drawable.ic_close), contentDescription = "Готово", tint = Color.White, modifier = Modifier.size(20.dp))
                }
            }
            Row(
                Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 4.dp)
            ) {
                when (sel) {
                    null -> {
                        Tool(R.drawable.ic_add, "Видео", onClick = onAddVideo)
                        Tool(R.drawable.ic_music, "Звук", enabled = hasVideo, onClick = onAddMusic)
                        Tool(R.drawable.ic_cut, "Разделить", enabled = hasVideo) { Editor.splitAt(positionMs) }
                        Tool(R.drawable.ic_filter, "Фильтры", enabled = hasVideo) { onPanel(Panel.FILTERS) }
                        Tool(R.drawable.ic_aspect, "Формат", enabled = hasVideo) { onPanel(Panel.FORMAT) }
                        Tool(R.drawable.ic_export, "Экспорт", enabled = hasVideo) { onPanel(Panel.EXPORT) }
                        Tool(R.drawable.ic_convert, "Конвертер") { openConverter() }
                        Tool(R.drawable.ic_new, "Новый", enabled = hasVideo || Editor.project.audios.isNotEmpty()) {
                            Editor.newProject()
                            seekTo(0)
                            Editor.message = "Новый проект. Старый можно вернуть кнопкой «Отменить»"
                        }
                    }
                    is Selection.Video -> {
                        val clip = Editor.video(sel.id)
                        Tool(R.drawable.ic_cut, "Разделить") { Editor.splitAt(positionMs) }
                        Tool(R.drawable.ic_delete, "Удалить") { Editor.deleteSelected() }
                        Tool(R.drawable.ic_speed, "Скорость") { onPanel(Panel.SPEED) }
                        Tool(R.drawable.ic_volume, "Громкость", enabled = clip?.hasAudio == true && clip.audioDetached.not()) { onPanel(Panel.VOLUME) }
                        Tool(R.drawable.ic_detach, "Звук отдельно", enabled = clip?.hasAudio == true && clip.audioDetached.not()) { Editor.detachAudio(sel.id) }
                        Tool(R.drawable.ic_copy, "Копия") { Editor.duplicateSelectedVideo() }
                        Tool(R.drawable.ic_left, "Влево") { Editor.moveSelectedVideo(-1) }
                        Tool(R.drawable.ic_right, "Вправо") { Editor.moveSelectedVideo(1) }
                    }
                    is Selection.Audio -> {
                        Tool(R.drawable.ic_cut, "Разделить") { Editor.splitAt(positionMs) }
                        Tool(R.drawable.ic_delete, "Удалить") { Editor.deleteSelected() }
                        Tool(R.drawable.ic_volume, "Громкость") { onPanel(Panel.VOLUME) }
                    }
                }
            }
        }
    }

    @Composable
    private fun Tool(icon: Int, label: String, enabled: Boolean = true, onClick: () -> Unit) {
        val tint = if (enabled) Color.White else Color(0x44FFFFFF)
        Column(
            Modifier
                .width(64.dp)
                .clip(RoundedCornerShape(12.dp))
                .clickable(enabled = enabled, onClick = onClick)
                .padding(vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(painterResource(icon), contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
            Spacer(Modifier.height(4.dp))
            Text(label, color = tint, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }

    // ------------------------------------------------------------------ panels

    @Composable
    private fun Sheet(title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) {
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = PanelBg
        ) {
            Column(
                Modifier
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(title, style = MaterialTheme.typography.titleLarge, color = Color.White, fontWeight = FontWeight.SemiBold)
                content()
            }
        }
    }

    @Composable
    private fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
        Text(
            text,
            color = Color.White,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier
                .padding(end = 8.dp, bottom = 8.dp)
                .clip(RoundedCornerShape(50))
                .background(if (selected) BrandGradient else SolidColor(TrackBg))
                .then(if (selected) Modifier else Modifier.border(1.dp, Color(0xFF3A3650), RoundedCornerShape(50)))
                .clickable(onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 8.dp)
        )
    }

    @Composable
    private fun SpeedSheet(onDismiss: () -> Unit) {
        val sel = Editor.selection as? Selection.Video ?: return onDismiss()
        val clip = Editor.video(sel.id) ?: return onDismiss()
        var value by remember(sel.id) { mutableFloatStateOf(clip.speed) }
        Sheet("Скорость: ${formatSpeed(value)}", onDismiss) {
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                listOf(0.25f, 0.5f, 0.75f, 1f, 1.5f, 2f, 3f, 4f).forEach { s ->
                    Chip(formatSpeed(s), value == s) {
                        value = s
                        Editor.setSpeed(sel.id, s)
                    }
                }
            }
            Slider(
                value = value,
                onValueChange = { value = (it * 20).toInt() / 20f },
                onValueChangeFinished = { Editor.setSpeed(sel.id, value) },
                valueRange = 0.25f..4f
            )
            Text(
                "Длина клипа: ${formatShort(((clip.outMs - clip.inMs) / value).toLong())}. Высота голоса сохраняется.",
                color = TextDim,
                style = MaterialTheme.typography.bodySmall
            )
        }
    }

    @Composable
    private fun VolumeSheet(onDismiss: () -> Unit) {
        val sel = Editor.selection ?: return onDismiss()
        val current = when (sel) {
            is Selection.Video -> Editor.video(sel.id)?.volume
            is Selection.Audio -> Editor.audio(sel.id)?.volume
        } ?: return onDismiss()
        var value by remember(sel) { mutableFloatStateOf(current) }
        Sheet("Громкость: ${(value * 100).toInt()}%", onDismiss) {
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                listOf(0f, 0.5f, 1f, 1.5f, 2f).forEach { v ->
                    Chip(if (v == 0f) "Выкл" else "${(v * 100).toInt()}%", value == v) {
                        value = v
                        Editor.setVolume(sel, v)
                    }
                }
            }
            Slider(
                value = value,
                onValueChange = { value = (it * 20).toInt() / 20f },
                onValueChangeFinished = { Editor.setVolume(sel, value) },
                valueRange = 0f..2f
            )
        }
    }

    @Composable
    private fun FilterSheet(onDismiss: () -> Unit) {
        val project = Editor.project
        var adjust by remember { mutableStateOf(project.adjust) }
        Sheet("Фильтры", onDismiss) {
            Text("Стиль", color = TextDim, style = MaterialTheme.typography.labelLarge)
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                FilterPreset.entries.forEach { f ->
                    Chip(f.label, project.filter == f) { Editor.setFilter(f) }
                }
            }
            AdjustSlider("Яркость", adjust.brightness) { v, done ->
                adjust = adjust.copy(brightness = v); if (done) Editor.setAdjust(adjust)
            }
            AdjustSlider("Контраст", adjust.contrast) { v, done ->
                adjust = adjust.copy(contrast = v); if (done) Editor.setAdjust(adjust)
            }
            AdjustSlider("Насыщенность", adjust.saturation) { v, done ->
                adjust = adjust.copy(saturation = v); if (done) Editor.setAdjust(adjust)
            }
            if (!adjust.isDefault) {
                TextButton(onClick = {
                    adjust = Adjust()
                    Editor.setAdjust(adjust)
                }) { Text("Сбросить настройки") }
            }
            Text("Фильтры применяются ко всему видео.", color = TextDim, style = MaterialTheme.typography.bodySmall)
        }
    }

    @Composable
    private fun AdjustSlider(label: String, value: Float, onChange: (Float, Boolean) -> Unit) {
        var v by remember(label, value) { mutableFloatStateOf(value) }
        Column {
            Row {
                Text(label, color = Color.White, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Text("${(v * 100).toInt()}", color = TextDim, style = MaterialTheme.typography.bodyMedium)
            }
            Slider(
                value = v,
                onValueChange = {
                    v = (it * 100).toInt() / 100f
                    onChange(v, false)
                },
                onValueChangeFinished = { onChange(v, true) },
                valueRange = -1f..1f
            )
        }
    }

    @Composable
    private fun FormatSheet(onDismiss: () -> Unit) {
        val project = Editor.project
        Sheet("Формат кадра", onDismiss) {
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                Aspect.entries.forEach { a ->
                    Chip(a.label, project.aspect == a) { Editor.setAspect(a) }
                }
            }
            Text("Как разместить видео в кадре", color = TextDim, style = MaterialTheme.typography.labelLarge)
            Row {
                Chip("Вписать (с полосами)", !project.fill) { Editor.setFill(false) }
                Chip("Заполнить (обрезать края)", project.fill) { Editor.setFill(true) }
            }
            Text("9:16 — TikTok, Reels, Shorts · 16:9 — YouTube · 1:1 и 4:5 — лента Instagram", color = TextDim, style = MaterialTheme.typography.bodySmall)
        }
    }

    @Composable
    private fun ExportSheet(context: android.content.Context, onDismiss: () -> Unit) {
        var quality by remember { mutableIntStateOf(1080) }
        Sheet("Экспорт", {
            if (Exporter.state != Exporter.State.RUNNING) {
                Exporter.reset()
                onDismiss()
            }
        }) {
            when (Exporter.state) {
                Exporter.State.IDLE -> {
                    Text("Качество", color = TextDim, style = MaterialTheme.typography.labelLarge)
                    Row {
                        listOf(480, 720, 1080).forEach { q ->
                            Chip("${q}p", quality == q) { quality = q }
                        }
                    }
                    val (w, h) = Editor.project.canvasSize(quality)
                    Text(
                        "Размер кадра: ${w}×$h · длительность ${formatShort(Editor.project.durationMs)} · MP4 (H.264)",
                        color = TextDim,
                        style = MaterialTheme.typography.bodySmall
                    )
                    GradientButton("Экспортировать") {
                        player?.pause()
                        Exporter.start(context, Editor.project, quality)
                    }
                }
                Exporter.State.RUNNING -> {
                    Text("Сохраняю видео… ${(Exporter.progress * 100).toInt()}%", color = Color.White)
                    LinearProgressIndicator(
                        progress = { Exporter.progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp))
                    )
                    Text("Не закрывайте приложение до окончания.", color = TextDim, style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { Exporter.cancel() }) { Text("Отмена") }
                }
                Exporter.State.DONE -> {
                    Text("Готово! Видео сохранено:", color = Color.White, style = MaterialTheme.typography.bodyLarge)
                    Text(Exporter.resultText, color = TextDim, style = MaterialTheme.typography.bodySmall)
                    val uri = Exporter.resultUri
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GradientButton("Поделиться", Modifier.weight(1f)) { uri?.let { shareVideo(it) } }
                        GradientButton("Открыть", Modifier.weight(1f)) { uri?.let { openVideo(it) } }
                    }
                    TextButton(onClick = {
                        Exporter.reset()
                        onDismiss()
                    }) { Text("Готово") }
                }
                Exporter.State.FAILED -> {
                    Text(Exporter.resultText, color = MaterialTheme.colorScheme.error)
                    GradientButton("Попробовать ещё раз") { Exporter.reset() }
                }
            }
        }
    }

    @Composable
    private fun GradientButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
        Box(
            modifier
                .fillMaxWidth()
                .height(50.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(BrandGradient)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            Text(text, color = Color.White, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        }
    }

    // ------------------------------------------------------------------ about

    private val githubUrl = "https://github.com/aliahunovsherzod1110762001-cpu/Lo-Pro-Video"
    private val privacyUrl = "https://github.com/aliahunovsherzod1110762001-cpu/Lo-Pro-Video/blob/main/PRIVACY.md"
    private val telegramUrl = "https://t.me/loproprogram"

    @Composable
    private fun AboutSheet(onDismiss: () -> Unit) {
        val version = remember {
            try {
                packageManager.getPackageInfo(packageName, 0).versionName ?: ""
            } catch (_: Exception) {
                ""
            }
        }
        var showLicense by remember { mutableStateOf(false) }
        var showLgpl by remember { mutableStateOf(false) }
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = PanelBg
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(64.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(BrandGradient),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_launcher_foreground),
                            contentDescription = null,
                            tint = Color.Unspecified,
                            modifier = Modifier.requiredSize(96.dp)
                        )
                    }
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Text("Lo Pro Video", style = MaterialTheme.typography.titleLarge, color = Color.White, fontWeight = FontWeight.Bold)
                        Text("Версия $version", style = MaterialTheme.typography.bodyMedium, color = TextDim)
                    }
                }
                Text(
                    "Видеоредактор и конвертер: монтаж на таймлайне, музыка, фильтры, экспорт в MP4, а также перевод видео, аудио и фото в другие форматы, обрезка, склейка и сжатие. Всё обрабатывается на телефоне, без интернета и рекламы.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White
                )
                InfoRow("Разработчик", "Lo Pro")
                InfoRow("Соавтор", "Claude (Anthropic)")
                InfoRow("Лицензия приложения", "Apache 2.0")
                LinkRow("Исходный код на GitHub") { openLink(githubUrl) }
                LinkRow("Политика конфиденциальности") { openLink(privacyUrl) }
                LinkRow("Telegram-канал") { openLink(telegramUrl) }

                Spacer(Modifier.height(6.dp))
                Text("Открытые библиотеки", style = MaterialTheme.typography.titleMedium, color = Color.White, fontWeight = FontWeight.SemiBold)
                listOf(
                    "AndroidX Media3 (Transformer, Effect, UI Compose)" to "Google · Apache 2.0",
                    "Jetpack Compose и Material 3" to "Google · Apache 2.0",
                    "AndroidX Core, Activity, Lifecycle" to "Google · Apache 2.0",
                    "Kotlin и kotlinx.coroutines" to "JetBrains · Apache 2.0",
                    "FFmpeg (через FFmpegKit) — конвертер форматов" to "FFmpeg и FFmpegKit · GNU LGPL 3.0"
                ).forEach { (name, license) -> InfoRow(name, license) }
                LinkRow("Исходный код FFmpeg") { openLink("https://ffmpeg.org/download.html") }
                LinkRow("Исходный код FFmpegKit (сборка для Android)") { openLink("https://github.com/ffmpegkit-maintained/ffmpeg-kit") }
                TextButton(onClick = { showLicense = !showLicense }) {
                    Text(if (showLicense) "Скрыть текст лицензии" else "Текст лицензии Apache 2.0")
                }
                if (showLicense) {
                    val text = remember {
                        try {
                            resources.openRawResource(R.raw.apache_license).bufferedReader().use { it.readText() }
                        } catch (_: Exception) {
                            "Apache License 2.0: https://www.apache.org/licenses/LICENSE-2.0"
                        }
                    }
                    Text(text, style = MaterialTheme.typography.bodySmall, color = TextDim)
                }
                TextButton(onClick = { showLgpl = !showLgpl }) {
                    Text(if (showLgpl) "Скрыть текст LGPL" else "Текст лицензии GNU LGPL 3.0")
                }
                if (showLgpl) {
                    val text = remember {
                        try {
                            resources.openRawResource(R.raw.lgpl_license).bufferedReader().use { it.readText() }
                        } catch (_: Exception) {
                            "GNU LGPL 3.0: https://www.gnu.org/licenses/lgpl-3.0.html"
                        }
                    }
                    Text(text, style = MaterialTheme.typography.bodySmall, color = TextDim)
                }
            }
        }
    }

    @Composable
    private fun InfoRow(title: String, value: String) {
        Column {
            Text(title, style = MaterialTheme.typography.labelMedium, color = TextDim)
            Text(value, style = MaterialTheme.typography.bodyLarge, color = Color.White)
        }
    }

    @Composable
    private fun LinkRow(title: String, onClick: () -> Unit) {
        Text(
            title,
            style = MaterialTheme.typography.bodyLarge,
            color = BrandPink,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onClick)
                .padding(vertical = 6.dp)
        )
    }

    private fun openConverter() {
        player?.pause()
        startActivity(Intent(this, ConverterActivity::class.java))
    }

    private fun openLink(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            Editor.message = "Нет браузера, чтобы открыть ссылку"
        }
    }

    private fun shareVideo(uri: Uri) {
        val send = Intent(Intent.ACTION_SEND)
            .setType("video/mp4")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(Intent.createChooser(send, "Отправить через…"))
        } catch (_: Exception) {
        }
    }

    private fun openVideo(uri: Uri) {
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "video/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(view)
        } catch (_: Exception) {
            Editor.message = "Нет приложения, чтобы открыть видео"
        }
    }
}
