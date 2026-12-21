@file:OptIn(ExperimentalMaterial3Api::class)

package com.lopro.video

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.ceil

/** Converter tools (besides plain format conversion). */
private enum class ConvTool(val icon: Int, val title: String, val subtitle: String, val mimes: Array<String>, val multiple: Boolean) {
    TRIM(R.drawable.ic_cut, "Обрезать", "Вырезать нужный кусок видео или музыки", arrayOf("video/*", "audio/*"), false),
    SPLIT(R.drawable.ic_split, "Разрезать на части", "Поделить длинный файл на куски по времени", arrayOf("video/*", "audio/*"), false),
    JOIN_VIDEO(R.drawable.ic_merge, "Склеить видео", "Несколько видео в одно", arrayOf("video/*"), true),
    JOIN_AUDIO(R.drawable.ic_merge, "Склеить аудио", "Несколько треков в один файл", arrayOf("audio/*", "video/*"), true),
    ADD_MUSIC(R.drawable.ic_music, "Видео + музыка", "Наложить музыку или заменить звук в видео", arrayOf("video/*"), false),
    EXTRACT(R.drawable.ic_audio_file, "Извлечь звук", "Звук из видео без потери качества, за секунды", arrayOf("video/*"), true),
    MUTE(R.drawable.ic_volume_off, "Убрать звук", "Видео без звука, за секунды", arrayOf("video/*"), true),
    COMPRESS(R.drawable.ic_compress, "Сжать видео", "Уменьшить размер файла", arrayOf("video/*"), true),
    ROTATE(R.drawable.ic_rotate, "Повернуть / отразить", "90°, 180° или зеркально", arrayOf("video/*"), true),
    VOLUME(R.drawable.ic_volume, "Громкость", "Тише, громче или выровнять звук", arrayOf("video/*", "audio/*"), true),
    INFO(R.drawable.ic_info, "Информация о файле", "Формат, кодеки, разрешение, битрейт", arrayOf("video/*", "audio/*", "image/*"), false)
}

private enum class ConvTab(val label: String) { FORMATS("Форматы"), TOOLS("Инструменты"), TASKS("Задачи") }

/** Which bottom sheet is open. */
private sealed interface ConvPanel {
    data class Options(val target: Target, val uris: List<Uri>) : ConvPanel
    data class Trim(val uri: Uri) : ConvPanel
    data class Split(val uri: Uri) : ConvPanel
    data class JoinVideo(val uris: List<Uri>) : ConvPanel
    data class JoinAudio(val uris: List<Uri>) : ConvPanel
    data class AddMusic(val video: Uri, val music: Uri?) : ConvPanel
    data class Compress(val uris: List<Uri>) : ConvPanel
    data class Rotate(val uris: List<Uri>) : ConvPanel
    data class Volume(val uris: List<Uri>) : ConvPanel
    data class Info(val uri: Uri) : ConvPanel
}

/** What the file picker was opened for. */
private sealed interface PickFor {
    data class Format(val target: Target) : PickFor
    data class ToolFiles(val tool: ConvTool) : PickFor
    data object Music : PickFor
    data object MoreVideos : PickFor
    data object MoreAudios : PickFor
}

/**
 * "Конвертер": change the format of video, audio and pictures, plus everyday tools
 * (cut, split, join, add music, extract or remove sound, compress, rotate, volume, file info).
 * Every job goes into the task list and runs in the background.
 */
class ConverterActivity : ComponentActivity() {

    /** Files shared into the app ("Поделиться" → Конвертер), waiting for a format or tool. */
    private val shared = mutableStateListOf<Uri>()
    private var panel by mutableStateOf<ConvPanel?>(null)
    private var tab by mutableStateOf(ConvTab.FORMATS)
    private var message by mutableStateOf<String?>(null)
    private var askedNotifications = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) takeShared(intent)
        if (Converter.jobs.isNotEmpty() && shared.isEmpty() && savedInstanceState == null) tab = ConvTab.TASKS
        setContent {
            AppTheme {
                Surface(Modifier.fillMaxSize(), color = EditorBg) {
                    Screen()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!takeShared(intent) && Converter.jobs.isNotEmpty()) tab = ConvTab.TASKS
    }

    override fun onStart() {
        super.onStart()
        Converter.appVisible = true
    }

    override fun onStop() {
        super.onStop()
        Converter.appVisible = false
    }

    private fun takeShared(intent: Intent?): Boolean {
        val uris = intent?.streamUris().orEmpty()
        if (uris.isEmpty()) return false
        shared.clear()
        shared.addAll(uris)
        tab = ConvTab.FORMATS
        return true
    }

    @Suppress("DEPRECATION")
    private fun Intent.streamUris(): List<Uri> = when (action) {
        Intent.ACTION_SEND -> listOfNotNull(
            if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        )
        Intent.ACTION_SEND_MULTIPLE -> (
            if (Build.VERSION.SDK_INT >= 33) getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
            ).orEmpty()
        else -> emptyList()
    }

    private fun keepAccess(uris: List<Uri>) {
        uris.forEach {
            try {
                contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
        }
    }

    private fun kindOf(uri: Uri): String = (contentResolver.getType(uri) ?: "").substringBefore('/')

    private fun names(uris: List<Uri>) = uris.map { displayName(this, it) }

    // ------------------------------------------------------------------ adding jobs

    private fun addJob(title: String, inputs: List<Uri>, op: Operation) {
        Converter.add(this, title, inputs, op)
    }

    /** One job per file: "MP3 · song.wav". */
    private fun addEach(label: String, uris: List<Uri>, op: (Uri) -> Operation) {
        uris.forEach { addJob("$label · ${displayName(this, it)}", listOf(it), op(it)) }
        afterAdd(uris.size)
    }

    private fun afterAdd(count: Int) {
        panel = null
        tab = ConvTab.TASKS
        message = if (count == 1) "Задача добавлена" else "Добавлено задач: $count"
    }

    // ------------------------------------------------------------------ screen

    @Composable
    private fun Screen() {
        val multiPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> onPicked(uris) }
        val singlePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> onPicked(listOfNotNull(uri)) }
        val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

        // the first job: ask once for notifications, so progress shows while the app is closed
        LaunchedEffect(Converter.jobs.size) {
            if (Converter.jobs.isNotEmpty() && !askedNotifications && Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this@ConverterActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                askedNotifications = true
                notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        LaunchedEffect(message) {
            if (message != null) {
                delay(2600)
                message = null
            }
        }

        openPicker = { what, mimes, multiple ->
            pending = what
            try {
                if (multiple) multiPicker.launch(mimes) else singlePicker.launch(mimes)
            } catch (_: Exception) {
                message = "Не найдено приложение для выбора файлов"
            }
        }

        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            TopBar()
            Tabs()
            Box(Modifier.weight(1f)) {
                when (tab) {
                    ConvTab.FORMATS -> FormatsTab()
                    ConvTab.TOOLS -> ToolsTab()
                    ConvTab.TASKS -> TasksTab()
                }
                message?.let { msg ->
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
        }
        panel?.let { PanelSheet(it) }
    }

    /** Opens the system file picker; set while the screen is shown. */
    private var openPicker: (PickFor, Array<String>, Boolean) -> Unit = { _, _, _ -> }

    /** What the open file picker is for. */
    private var pending: PickFor? = null

    private fun mimesFor(kind: MediaKind) = when (kind) {
        MediaKind.VIDEO -> arrayOf("video/*")
        MediaKind.AUDIO -> arrayOf("audio/*", "video/*")
        MediaKind.IMAGE -> arrayOf("image/*")
    }

    private fun fits(kind: MediaKind, uri: Uri): Boolean {
        val k = kindOf(uri)
        return when (kind) {
            MediaKind.VIDEO -> k == "video"
            MediaKind.AUDIO -> k == "audio" || k == "video"
            MediaKind.IMAGE -> k == "image"
        } || k.isEmpty()
    }

    private fun chooseFormat(target: Target) {
        if (shared.isNotEmpty()) {
            val ok = shared.filter { fits(target.kind, it) }
            if (ok.isNotEmpty()) {
                shared.clear()
                panel = ConvPanel.Options(target, ok)
                return
            }
            message = "Эти файлы не подходят для ${target.label} — выберите другие"
        }
        openPicker(PickFor.Format(target), mimesFor(target.kind), true)
    }

    private fun chooseTool(tool: ConvTool) {
        if (shared.isNotEmpty()) {
            val files = shared.toList()
            shared.clear()
            onFiles(PickFor.ToolFiles(tool), if (tool.multiple) files else files.take(1))
            return
        }
        openPicker(PickFor.ToolFiles(tool), tool.mimes, tool.multiple)
    }

    private fun onPicked(uris: List<Uri>) {
        val what = pending ?: return
        pending = null
        if (uris.isEmpty()) return
        keepAccess(uris)
        onFiles(what, uris)
    }

    private fun onFiles(what: PickFor, uris: List<Uri>) {
        when (what) {
            is PickFor.Format -> panel = ConvPanel.Options(what.target, uris)
            is PickFor.ToolFiles -> when (what.tool) {
                ConvTool.TRIM -> panel = ConvPanel.Trim(uris[0])
                ConvTool.SPLIT -> panel = ConvPanel.Split(uris[0])
                ConvTool.JOIN_VIDEO -> panel = ConvPanel.JoinVideo(uris)
                ConvTool.JOIN_AUDIO -> panel = ConvPanel.JoinAudio(uris)
                ConvTool.ADD_MUSIC -> panel = ConvPanel.AddMusic(uris[0], null)
                ConvTool.EXTRACT -> addEach("Звук из видео", uris) { Operation.ExtractAudio }
                ConvTool.MUTE -> addEach("Без звука", uris) { Operation.Mute }
                ConvTool.COMPRESS -> panel = ConvPanel.Compress(uris)
                ConvTool.ROTATE -> panel = ConvPanel.Rotate(uris)
                ConvTool.VOLUME -> panel = ConvPanel.Volume(uris)
                ConvTool.INFO -> panel = ConvPanel.Info(uris[0])
            }
            PickFor.Music -> (panel as? ConvPanel.AddMusic)?.let { panel = it.copy(music = uris[0]) }
            PickFor.MoreVideos -> (panel as? ConvPanel.JoinVideo)?.let { panel = it.copy(uris = (it.uris + uris).distinct()) }
            PickFor.MoreAudios -> (panel as? ConvPanel.JoinAudio)?.let { panel = it.copy(uris = (it.uris + uris).distinct()) }
        }
    }

    @Composable
    private fun TopBar() {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 12.dp, top = 6.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { finish() }) {
                Icon(painterResource(R.drawable.ic_back), contentDescription = "Назад", tint = Color.White)
            }
            Column(Modifier.weight(1f)) {
                Text("Конвертер", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Color.White)
                Text("Видео · аудио · фото", style = MaterialTheme.typography.labelSmall, color = TextDim)
            }
        }
    }

    @Composable
    private fun Tabs() {
        val active = Converter.jobs.count { !it.finished }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(TrackBg)
                .padding(4.dp)
        ) {
            ConvTab.entries.forEach { t ->
                val selected = tab == t
                Row(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (selected) BrandGradient else SolidColor(Color.Transparent))
                        .clickable { tab = t }
                        .padding(vertical = 9.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        t.label,
                        color = if (selected) Color.White else TextDim,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                    )
                    if (t == ConvTab.TASKS && active > 0) {
                        Spacer(Modifier.width(6.dp))
                        Box(
                            Modifier
                                .clip(CircleShape)
                                .background(if (selected) Color(0x55FFFFFF) else BrandPink)
                                .padding(horizontal = 7.dp, vertical = 1.dp)
                        ) {
                            Text("$active", color = Color.White, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun SharedBanner() {
        if (shared.isEmpty()) return
        Row(
            Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFF2A2140))
                .padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Получено файлов: ${shared.size}", color = Color.White, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                Text("Выберите формат или инструмент", color = TextDim, style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = { shared.clear() }) { Text("Сбросить") }
        }
    }

    // ------------------------------------------------------------------ formats

    /** False on 32-bit phones, where FFmpeg can't run (checked once, in the background). */
    @Composable
    private fun rememberFfmpegAvailable(): Boolean {
        val state = produceState(true) { value = withContext(Dispatchers.Default) { Converter.ffmpegAvailable } }
        return state.value
    }

    @Composable
    private fun LimitedNote() {
        if (rememberFfmpegAvailable()) return
        Text(
            "На этом телефоне 32-битный процессор: работают MP4, сжатие, поворот, склейка видео, точная обрезка видео и фото в JPG, PNG, WEBP. Остальные форматы требуют 64-битный телефон.",
            color = Color.White,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFF3A2A12))
                .padding(12.dp)
        )
    }

    @Composable
    private fun FormatsTab() {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            LimitedNote()
            SharedBanner()
            Section("Видео", "Любое видео → в выбранный формат", R.drawable.ic_movie)
            FormatGrid(Target.entries.filter { it.kind == MediaKind.VIDEO })
            Section("Аудио", "Музыка или звук из видео → в выбранный формат", R.drawable.ic_music)
            FormatGrid(Target.entries.filter { it.kind == MediaKind.AUDIO })
            Section("Фото", "Картинки, в том числе HEIC с iPhone", R.drawable.ic_image)
            FormatGrid(Target.entries.filter { it.kind == MediaKind.IMAGE })
            Spacer(Modifier.height(16.dp))
        }
    }

    @Composable
    private fun Section(title: String, subtitle: String, icon: Int) {
        Row(Modifier.padding(top = 10.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(BrandGradient),
                contentAlignment = Alignment.Center
            ) {
                Icon(painterResource(icon), contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(10.dp))
            Column {
                Text(title, color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(subtitle, color = TextDim, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    @Composable
    private fun FormatGrid(targets: List<Target>) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            targets.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { t -> FormatTile(t, Modifier.weight(1f)) }
                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }

    @Composable
    private fun FormatTile(t: Target, modifier: Modifier) {
        Column(
            modifier
                .height(74.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(TrackBg)
                .border(1.dp, Color(0xFF2C283C), RoundedCornerShape(14.dp))
                .clickable { chooseFormat(t) }
                .padding(horizontal = 10.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Text(t.label, color = Color.White, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 1)
            Text(t.hint, color = TextDim, style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }

    // ------------------------------------------------------------------ tools

    @Composable
    private fun ToolsTab() {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LimitedNote()
            SharedBanner()
            ConvTool.entries.forEach { t ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(TrackBg)
                        .clickable { chooseTool(t) }
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier
                            .size(42.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(BrandGradient),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(painterResource(t.icon), contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(t.title, color = Color.White, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                        Text(t.subtitle, color = TextDim, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }

    // ------------------------------------------------------------------ tasks

    @Composable
    private fun TasksTab() {
        val jobs = Converter.jobs
        if (jobs.isEmpty()) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(painterResource(R.drawable.ic_list), contentDescription = null, tint = TextDim, modifier = Modifier.size(48.dp))
                Spacer(Modifier.height(12.dp))
                Text("Задач пока нет", color = Color.White, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp))
                Text(
                    "Выберите формат или инструмент — задача появится здесь. Можно добавить сразу много файлов: они сделаются по очереди, даже если закрыть приложение.",
                    color = TextDim,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )
            }
            return
        }
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val left = jobs.count { !it.finished }
                Text(
                    if (left > 0) "В работе и в очереди: $left" else "Все задачи завершены",
                    color = TextDim,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.weight(1f)
                )
                if (left > 0) TextButton(onClick = { Converter.cancelAll() }) { Text("Отменить всё") }
                if (jobs.any { it.finished }) TextButton(onClick = { Converter.clearFinished() }) { Text("Очистить") }
            }
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(jobs, key = { it.id }) { job -> JobCard(job) }
            }
        }
    }

    @Composable
    private fun JobCard(job: ConvertJob) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(TrackBg)
                .padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 6.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    job.title,
                    color = Color.White,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                val (label, color) = when (job.state) {
                    JobState.WAITING -> "В очереди" to TextDim
                    JobState.RUNNING -> "${(job.progress * 100).toInt()}%" to BrandPink
                    JobState.DONE -> "Готово" to Color(0xFF34D399)
                    JobState.FAILED -> "Ошибка" to MaterialTheme.colorScheme.error
                    JobState.CANCELLED -> "Отменено" to TextDim
                }
                Text(label, color = color, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 8.dp))
            }
            if (job.names.size > 1) {
                Text(
                    "Файлов: ${job.names.size} · " + job.names.joinToString(", "),
                    color = TextDim,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(end = 8.dp)
                )
            }
            when (job.state) {
                JobState.WAITING -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Ждёт своей очереди", color = TextDim, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = { Converter.cancel(job) }) { Text("Отмена") }
                }
                JobState.RUNNING -> {
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(
                        progress = { job.progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(end = 8.dp)
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(job.detail, color = TextDim, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { Converter.cancel(job) }) { Text("Отмена") }
                    }
                }
                JobState.DONE -> {
                    Spacer(Modifier.height(4.dp))
                    job.results.take(8).forEach { r -> ResultRow(r) }
                    if (job.results.size > 8) {
                        Text("и ещё ${job.results.size - 8}", color = TextDim, style = MaterialTheme.typography.bodySmall)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Сохранено: " + (job.results.firstOrNull()?.where?.substringBeforeLast('/') ?: ""),
                            color = TextDim,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        if (job.results.size > 1) TextButton(onClick = { shareAll(job.results) }) { Text("Отправить все") }
                        TextButton(onClick = { Converter.remove(job) }) { Text("Убрать") }
                    }
                }
                JobState.FAILED, JobState.CANCELLED -> {
                    if (job.state == JobState.FAILED) {
                        SelectionContainer {
                            Text(
                                job.detail,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(top = 4.dp, end = 8.dp)
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                        TextButton(onClick = { Converter.retry(this@ConverterActivity, job) }) { Text("Повторить") }
                        TextButton(onClick = { Converter.remove(job) }) { Text("Убрать") }
                    }
                }
            }
        }
    }

    @Composable
    private fun ResultRow(r: SavedMedia) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val icon = when (r.mime.substringBefore('/')) {
                "audio" -> R.drawable.ic_music
                "image" -> R.drawable.ic_image
                else -> R.drawable.ic_movie
            }
            Icon(painterResource(icon), contentDescription = null, tint = TextDim, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                r.name,
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = { open(r) }) {
                Icon(painterResource(R.drawable.ic_play_circle), contentDescription = "Открыть", tint = Color.White)
            }
            IconButton(onClick = { share(r) }) {
                Icon(painterResource(R.drawable.ic_share), contentDescription = "Поделиться", tint = Color.White)
            }
        }
    }

    private fun open(r: SavedMedia) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(r.uri, r.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) {
            message = "Нет приложения, чтобы открыть ${r.name.substringAfterLast('.').uppercase()}"
        }
    }

    private fun share(r: SavedMedia) {
        val send = Intent(Intent.ACTION_SEND).setType(r.mime).putExtra(Intent.EXTRA_STREAM, r.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(Intent.createChooser(send, "Отправить через…"))
        } catch (_: Exception) {
        }
    }

    private fun shareAll(list: List<SavedMedia>) {
        val types = list.map { it.mime.substringBefore('/') }.distinct()
        val send = Intent(Intent.ACTION_SEND_MULTIPLE)
            .setType(if (types.size == 1) types[0] + "/*" else "*/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(list.map { it.uri }))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(Intent.createChooser(send, "Отправить через…"))
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------ sheets

    @Composable
    private fun PanelSheet(p: ConvPanel) {
        val close = { panel = null }
        when (p) {
            is ConvPanel.Options -> OptionsSheet(p, close)
            is ConvPanel.Trim -> TrimSheet(p.uri, close)
            is ConvPanel.Split -> SplitSheet(p.uri, close)
            is ConvPanel.JoinVideo -> JoinVideoSheet(p, close)
            is ConvPanel.JoinAudio -> JoinAudioSheet(p, close)
            is ConvPanel.AddMusic -> AddMusicSheet(p, close)
            is ConvPanel.Compress -> CompressSheet(p.uris, close)
            is ConvPanel.Rotate -> RotateSheet(p.uris, close)
            is ConvPanel.Volume -> VolumeSheet(p.uris, close)
            is ConvPanel.Info -> InfoSheet(p.uri, close)
        }
    }

    @Composable
    private fun Sheet(title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) {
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
                Text(title, style = MaterialTheme.typography.titleLarge, color = Color.White, fontWeight = FontWeight.SemiBold)
                content()
            }
        }
    }

    @Composable
    private fun Label(text: String) {
        Text(text, color = TextDim, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 4.dp))
    }

    @Composable
    private fun Hint(text: String) {
        Text(text, color = TextDim, style = MaterialTheme.typography.bodySmall)
    }

    @Composable
    private fun <T> Choices(options: List<Pair<T, String>>, selected: T, enabled: Boolean = true, onSelect: (T) -> Unit) {
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            options.forEach { (value, label) ->
                val on = value == selected
                Text(
                    label,
                    color = if (enabled) Color.White else Color(0x55FFFFFF),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier
                        .padding(end = 8.dp)
                        .clip(RoundedCornerShape(50))
                        .background(if (on && enabled) BrandGradient else SolidColor(TrackBg))
                        .then(if (on && enabled) Modifier else Modifier.border(1.dp, Color(0xFF3A3650), RoundedCornerShape(50)))
                        .clickable(enabled = enabled) { onSelect(value) }
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                )
            }
        }
    }

    @Composable
    private fun StartButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
        Box(
            Modifier
                .padding(top = 6.dp)
                .fillMaxWidth()
                .height(50.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(if (enabled) BrandGradient else SolidColor(TrackBg))
                .clickable(enabled = enabled, onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            Text(text, color = if (enabled) Color.White else TextDim, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        }
    }

    @Composable
    private fun FilesLine(uris: List<Uri>) {
        val list = remember(uris) { names(uris) }
        Text(
            (if (list.size == 1) "" else "Файлов: ${list.size} · ") + list.joinToString(", "),
            color = Color.White,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }

    /** File facts loaded in the background (null while loading). */
    @Composable
    private fun rememberFacts(uri: Uri): MediaFacts? {
        val state = produceState<MediaFacts?>(null, uri) {
            value = withContext(Dispatchers.IO) {
                try {
                    inspect(this@ConverterActivity, uri)
                } catch (_: Throwable) {
                    null
                }
            }
        }
        return state.value
    }

    @Composable
    private fun Loading() {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 12.dp)) {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(12.dp))
            Text("Читаю файл…", color = TextDim)
        }
    }

    private val sizes = listOf(0 to "Как у исходного", 1080 to "1080p", 720 to "720p", 480 to "480p", 360 to "360p")

    @Composable
    private fun OptionsSheet(p: ConvPanel.Options, onDismiss: () -> Unit) {
        val t = p.target
        var video by remember(p) { mutableStateOf(VideoOptions()) }
        var audio by remember(p) { mutableStateOf(AudioOptions()) }
        var image by remember(p) { mutableStateOf(ImageOptions(quality = if (t == Target.WEBP) 85 else 92)) }
        Sheet("В формат ${t.label}", onDismiss) {
            FilesLine(p.uris)
            when {
                t == Target.GIF -> {
                    Label("Ширина")
                    Choices(listOf(320 to "320", 480 to "480", 640 to "640", 800 to "800"), video.gifWidth) { video = video.copy(gifWidth = it) }
                    Label("Кадров в секунду")
                    Choices(listOf(8 to "8", 12 to "12", 15 to "15", 20 to "20"), video.gifFps) { video = video.copy(gifFps = it) }
                    Label("Длина (с начала видео)")
                    Choices(listOf(5 to "5 с", 10 to "10 с", 20 to "20 с", 30 to "30 с", 0 to "Всё видео"), video.gifSeconds) { video = video.copy(gifSeconds = it) }
                    Hint("Длинные и широкие GIF весят очень много. Нужный кусок можно сначала вырезать инструментом «Обрезать».")
                }
                t.kind == MediaKind.VIDEO -> {
                    Label("Качество")
                    Choices(VQuality.entries.map { it to it.label }, video.quality) { video = video.copy(quality = it) }
                    Label("Размер кадра")
                    Choices(sizes, video.shortSide) { video = video.copy(shortSide = it) }
                    Label("Звук")
                    Choices(listOf(false to "Оставить", true to "Без звука"), video.removeAudio) { video = video.copy(removeAudio = it) }
                    Hint(
                        when (t) {
                            Target.MP4, Target.MP4_HEVC, Target.MKV, Target.MOV, Target.WEBM ->
                                "«Как у исходного»: если можно, файл просто переупакуется — без потери качества и за секунды. Иначе кодирует сам телефон (быстро)."
                            Target.THREE_GP -> "3GP: по умолчанию 360p — для простых телефонов."
                            else -> "${t.label} кодируется процессором: это дольше, чем MP4. Нужные кодеки встроены в приложение."
                        }
                    )
                }
                t.kind == MediaKind.AUDIO -> {
                    if (t.lossyAudio) {
                        Label("Битрейт (качество)")
                        val rates = listOf(320, 256, 192, 160, 128, 96, 64).filter { !(t == Target.OPUS && it > 256) && !(t == Target.WMA && it > 192) }
                        Choices(rates.map { it to "$it кбит/с" }, audio.bitrate) { audio = audio.copy(bitrate = it) }
                    }
                    if (t != Target.AMR) {
                        if (t != Target.OPUS) {
                            Label("Частота")
                            Choices(listOf(0 to "Как у исходного", 48000 to "48 кГц", 44100 to "44.1 кГц", 32000 to "32 кГц", 22050 to "22 кГц"), audio.sampleRate) {
                                audio = audio.copy(sampleRate = it)
                            }
                        }
                        Label("Каналы")
                        Choices(listOf(0 to "Как у исходного", 2 to "Стерео", 1 to "Моно"), audio.channels) { audio = audio.copy(channels = it) }
                    } else {
                        Hint("AMR — 8 кГц, моно: для записи голоса, файлы очень маленькие.")
                    }
                    Label("Громкость")
                    Choices(
                        listOf(1f to "Без изменений", AudioOptions.NORMALIZE to "Выровнять", 0.5f to "50%", 1.5f to "150%", 2f to "200%"),
                        audio.volume
                    ) { audio = audio.copy(volume = it) }
                    Hint("Из видео берётся только звук. «Выровнять» делает громкость ровной, как на радио.")
                }
                else -> {
                    Label("Размер (по длинной стороне)")
                    if (t == Target.ICO) {
                        Hint("Значок делается размером до 256×256.")
                    } else {
                        Choices(listOf(0 to "Как у исходного", 3840 to "3840", 1920 to "1920", 1280 to "1280", 800 to "800", 512 to "512"), image.longSide) {
                            image = image.copy(longSide = it)
                        }
                    }
                    if (t == Target.JPG || t == Target.WEBP) {
                        Label("Качество")
                        Choices(listOf(95 to "Максимальное", 92 to "Высокое", 85 to "Хорошее", 70 to "Среднее", 50 to "Низкое"), image.quality) {
                            image = image.copy(quality = it)
                        }
                    }
                    if (t == Target.JPG || t == Target.BMP) Hint("Прозрачные места станут белыми.")
                }
            }
            StartButton(if (p.uris.size == 1) "Начать" else "Начать (${p.uris.size})") {
                addEach(t.label, p.uris) { Operation.Convert(t, video, audio, image) }
            }
        }
    }

    @Composable
    private fun TrimSheet(uri: Uri, onDismiss: () -> Unit) {
        val facts = rememberFacts(uri)
        Sheet("Обрезать", onDismiss) {
            FilesLine(listOf(uri))
            if (facts == null) {
                Loading()
                return@Sheet
            }
            val total = facts.durationMs.toFloat()
            if (total <= 0f) {
                Hint("Не удалось узнать длину файла.")
                return@Sheet
            }
            var range by remember(facts) { mutableStateOf(0f..total) }
            var exact by remember(facts) { mutableStateOf(false) }
            fun move(start: Boolean, deltaMs: Float) {
                range = if (start) (range.start + deltaMs).coerceIn(0f, range.endInclusive - 100f)..range.endInclusive
                else range.start..(range.endInclusive + deltaMs).coerceIn(range.start + 100f, total)
            }
            if (facts.hasVideo) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Frame(uri, range.start.toLong(), "Начало", Modifier.weight(1f))
                    Frame(uri, range.endInclusive.toLong(), "Конец", Modifier.weight(1f))
                }
            }
            RangeSlider(value = range, onValueChange = { range = it }, valueRange = 0f..total)
            Row {
                Column(Modifier.weight(1f)) {
                    Text("Начало", color = TextDim, style = MaterialTheme.typography.labelMedium)
                    Text(formatPrecise(range.start.toLong()), color = Color.White, style = MaterialTheme.typography.titleMedium)
                }
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Длина", color = TextDim, style = MaterialTheme.typography.labelMedium)
                    Text(formatPrecise((range.endInclusive - range.start).toLong()), color = BrandPink, style = MaterialTheme.typography.titleMedium)
                }
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                    Text("Конец", color = TextDim, style = MaterialTheme.typography.labelMedium)
                    Text(formatPrecise(range.endInclusive.toLong()), color = Color.White, style = MaterialTheme.typography.titleMedium)
                }
            }
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                TextButton(onClick = { move(true, -1000f) }) { Text("Начало −1 с") }
                TextButton(onClick = { move(true, 1000f) }) { Text("Начало +1 с") }
                TextButton(onClick = { move(false, -1000f) }) { Text("Конец −1 с") }
                TextButton(onClick = { move(false, 1000f) }) { Text("Конец +1 с") }
            }
            Label("Способ")
            Choices(listOf(false to "Быстро, без потерь", true to "Точно до кадра"), exact) { exact = it }
            Hint(
                if (exact) "Точно: файл перекодируется (видео — в MP4). Дольше, зато ровно с выбранного кадра."
                else "Быстро: без перекодирования, за секунды. Начало может сдвинуться на 1–2 с к ближайшему ключевому кадру."
            )
            StartButton("Вырезать") {
                addJob("Обрезка · ${facts.name}", listOf(uri), Operation.Trim(range.start.toLong(), range.endInclusive.toLong(), exact))
                afterAdd(1)
            }
        }
    }

    /** A still frame of a video at [atMs], loaded a moment after the slider stops. */
    @Composable
    private fun Frame(uri: Uri, atMs: Long, label: String, modifier: Modifier) {
        var bitmap by remember { mutableStateOf<Bitmap?>(null) }
        LaunchedEffect(atMs / 100) {
            delay(250)
            bitmap = withContext(Dispatchers.IO) { thumbnail(this@ConverterActivity, uri, atMs, 240) }
        }
        Box(
            modifier
                .aspectRatio(16 / 9f)
                .clip(RoundedCornerShape(10.dp))
                .background(Color.Black),
            contentAlignment = Alignment.BottomStart
        ) {
            bitmap?.let {
                Image(it.asImageBitmap(), contentDescription = label, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            }
            Text(
                label,
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier
                    .padding(4.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0x99000000))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
    }

    @Composable
    private fun SplitSheet(uri: Uri, onDismiss: () -> Unit) {
        val facts = rememberFacts(uri)
        Sheet("Разрезать на части", onDismiss) {
            FilesLine(listOf(uri))
            if (facts == null) {
                Loading()
                return@Sheet
            }
            val total = facts.durationMs
            if (total <= 0) {
                Hint("Не удалось узнать длину файла.")
                return@Sheet
            }
            var partMs by remember(facts) { mutableStateOf(60_000L) }
            Text("Длина файла: ${formatShort(total)}", color = TextDim, style = MaterialTheme.typography.bodyMedium)
            Label("Длина одной части")
            Choices(
                listOf(15_000L to "15 с", 30_000L to "30 с", 60_000L to "1 мин", 120_000L to "2 мин", 300_000L to "5 мин",
                    600_000L to "10 мин", 900_000L to "15 мин", 1_800_000L to "30 мин"),
                partMs
            ) { partMs = it }
            Label("Или на равные части")
            val equal = listOf(2 to "2 части", 3 to "3 части", 4 to "4 части", 5 to "5 частей", 10 to "10 частей")
                .map { (n, label) -> ceil(total.toDouble() / n).toLong() + 1 to label }
            Choices(equal, partMs) { partMs = it }
            val parts = ceil(total.toDouble() / partMs).toInt()
            Text("Получится частей: $parts", color = Color.White, style = MaterialTheme.typography.bodyLarge)
            Hint("Режется без перекодирования, поэтому быстро и без потери качества. Границы частей могут сдвинуться на 1–2 с к ключевым кадрам.")
            StartButton("Разрезать", enabled = parts in 2..500) {
                addJob("Разрезать на $parts · ${facts.name}", listOf(uri), Operation.Split(partMs))
                afterAdd(1)
            }
        }
    }

    @Composable
    private fun OrderList(uris: List<Uri>, onChange: (List<Uri>) -> Unit) {
        val list = remember(uris) { uris.zip(names(uris)) }
        Column {
            list.forEachIndexed { i, (uri, name) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${i + 1}.", color = TextDim, modifier = Modifier.width(26.dp))
                    Text(name, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    IconButton(onClick = { onChange(uris.toMutableList().apply { add(i - 1, removeAt(i)) }) }, enabled = i > 0) {
                        Icon(painterResource(R.drawable.ic_up), contentDescription = "Выше", tint = if (i > 0) Color.White else Color(0x33FFFFFF))
                    }
                    IconButton(onClick = { onChange(uris.toMutableList().apply { add(i + 1, removeAt(i)) }) }, enabled = i < uris.size - 1) {
                        Icon(painterResource(R.drawable.ic_down), contentDescription = "Ниже", tint = if (i < uris.size - 1) Color.White else Color(0x33FFFFFF))
                    }
                    IconButton(onClick = { onChange(uris.filter { it != uri }) }) {
                        Icon(painterResource(R.drawable.ic_close), contentDescription = "Убрать", tint = TextDim)
                    }
                }
            }
        }
    }

    @Composable
    private fun JoinVideoSheet(p: ConvPanel.JoinVideo, onDismiss: () -> Unit) {
        var quality by remember { mutableIntStateOf(720) }
        var aspect by remember { mutableFloatStateOf(0f) }
        Sheet("Склеить видео", onDismiss) {
            Hint("Порядок можно поменять стрелками.")
            OrderList(p.uris) { panel = p.copy(uris = it) }
            TextButton(onClick = { openPicker(PickFor.MoreVideos, arrayOf("video/*"), true) }) { Text("+ Добавить ещё видео") }
            Label("Качество")
            Choices(listOf(480 to "480p", 720 to "720p", 1080 to "1080p"), quality) { quality = it }
            Label("Формат кадра")
            Choices(listOf(0f to "Как у первого", 16 / 9f to "16:9", 9 / 16f to "9:16", 1f to "1:1", 4 / 3f to "4:3"), aspect) { aspect = it }
            Hint("Видео разного размера вписываются в кадр с чёрными полосами. Результат — MP4 (H.264).")
            StartButton(if (p.uris.size < 2) "Нужно минимум 2 видео" else "Склеить ${p.uris.size} видео", enabled = p.uris.size >= 2) {
                addJob("Склейка · ${p.uris.size} видео", p.uris, Operation.JoinVideo(quality, aspect))
                afterAdd(1)
            }
        }
    }

    @Composable
    private fun JoinAudioSheet(p: ConvPanel.JoinAudio, onDismiss: () -> Unit) {
        var target by remember { mutableStateOf(Target.MP3) }
        var bitrate by remember { mutableIntStateOf(192) }
        Sheet("Склеить аудио", onDismiss) {
            Hint("Порядок можно поменять стрелками. Можно брать и видео — возьмётся только звук.")
            OrderList(p.uris) { panel = p.copy(uris = it) }
            TextButton(onClick = { openPicker(PickFor.MoreAudios, arrayOf("audio/*", "video/*"), true) }) { Text("+ Добавить ещё") }
            Label("Формат")
            Choices(listOf(Target.MP3, Target.M4A, Target.WAV, Target.FLAC, Target.OGG, Target.OPUS).map { it to it.label }, target) { target = it }
            if (target.lossyAudio) {
                Label("Битрейт")
                Choices(listOf(320, 256, 192, 128).map { it to "$it кбит/с" }, bitrate) { bitrate = it }
            }
            StartButton(if (p.uris.size < 2) "Нужно минимум 2 файла" else "Склеить ${p.uris.size} файла(ов)", enabled = p.uris.size >= 2) {
                addJob("Склейка · ${p.uris.size} аудио → ${target.label}", p.uris, Operation.JoinAudio(target, bitrate))
                afterAdd(1)
            }
        }
    }

    @Composable
    private fun AddMusicSheet(p: ConvPanel.AddMusic, onDismiss: () -> Unit) {
        val facts = rememberFacts(p.video)
        var mix by remember { mutableStateOf(false) }
        var volume by remember { mutableFloatStateOf(1f) }
        var loop by remember { mutableStateOf(true) }
        Sheet("Видео + музыка", onDismiss) {
            Label("Видео")
            FilesLine(listOf(p.video))
            Label("Музыка")
            if (p.music == null) {
                StartButton("Выбрать музыку") { openPicker(PickFor.Music, arrayOf("audio/*", "video/*"), false) }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { FilesLine(listOf(p.music)) }
                    TextButton(onClick = { openPicker(PickFor.Music, arrayOf("audio/*", "video/*"), false) }) { Text("Другая") }
                }
            }
            val canMix = facts?.hasAudio == true
            Label("Звук видео")
            Choices(listOf(false to "Заменить музыкой", true to "Смешать с музыкой"), mix && canMix, enabled = canMix) { mix = it }
            if (facts != null && !facts.hasAudio) Hint("В этом видео нет своего звука — музыка просто добавится.")
            Label("Громкость музыки")
            Choices(listOf(0.3f to "30%", 0.5f to "50%", 1f to "100%", 1.5f to "150%"), volume) { volume = it }
            Label("Если музыка короче видео")
            Choices(listOf(true to "Повторять", false to "Дальше тишина"), loop) { loop = it }
            Hint("Видео не перекодируется — готово за секунды, качество картинки не меняется.")
            StartButton("Сделать", enabled = p.music != null) {
                val music = p.music ?: return@StartButton
                addJob("Видео + музыка · ${displayName(this@ConverterActivity, p.video)}", listOf(p.video),
                    Operation.AddAudio(music, mix && canMix, volume, loop))
                afterAdd(1)
            }
        }
    }

    @Composable
    private fun CompressSheet(uris: List<Uri>, onDismiss: () -> Unit) {
        var factor by remember { mutableFloatStateOf(0.5f) }
        var shortSide by remember { mutableIntStateOf(0) }
        Sheet("Сжать видео", onDismiss) {
            FilesLine(uris)
            Label("Насколько сжать")
            Choices(listOf(0.7f to "Слабо (~70%)", 0.5f to "Средне (~50%)", 0.3f to "Сильно (~30%)", 0.15f to "Максимально (~15%)"), factor) { factor = it }
            Label("Размер кадра")
            Choices(sizes.filter { it.first != 360 }, shortSide) { shortSide = it }
            Hint("В скобках — примерный размер от исходного. Чем сильнее сжатие, тем хуже картинка. Результат — MP4 (H.264).")
            StartButton(if (uris.size == 1) "Сжать" else "Сжать (${uris.size})") {
                addEach("Сжатие", uris) { Operation.Compress(factor, shortSide) }
            }
        }
    }

    @Composable
    private fun RotateSheet(uris: List<Uri>, onDismiss: () -> Unit) {
        var choice by remember { mutableIntStateOf(0) }
        val options = listOf(
            Operation.Rotate(90, false, false) to "↻ 90° вправо",
            Operation.Rotate(270, false, false) to "↺ 90° влево",
            Operation.Rotate(180, false, false) to "180°",
            Operation.Rotate(0, true, false) to "Зеркально ↔",
            Operation.Rotate(0, false, true) to "Перевернуть ↕"
        )
        Sheet("Повернуть / отразить", onDismiss) {
            FilesLine(uris)
            Choices(options.indices.map { it to options[it].second }, choice) { choice = it }
            Hint("Результат — MP4 (H.264), качество как у исходного.")
            StartButton(if (uris.size == 1) "Сделать" else "Сделать (${uris.size})") {
                val op = options[choice].first
                addEach("Поворот", uris) { op }
            }
        }
    }

    @Composable
    private fun VolumeSheet(uris: List<Uri>, onDismiss: () -> Unit) {
        var gain by remember { mutableFloatStateOf(AudioOptions.NORMALIZE) }
        Sheet("Громкость", onDismiss) {
            FilesLine(uris)
            Choices(
                listOf(AudioOptions.NORMALIZE to "Выровнять", 0.5f to "50%", 0.75f to "75%", 1.5f to "150%", 2f to "200%", 3f to "300%"),
                gain
            ) { gain = it }
            Hint("«Выровнять» делает звук ровным: тихие места громче, громкие — тише. Видео не перекодируется, меняется только звук.")
            StartButton(if (uris.size == 1) "Сделать" else "Сделать (${uris.size})") {
                addEach("Громкость", uris) { Operation.Volume(gain) }
            }
        }
    }

    @Composable
    private fun InfoSheet(uri: Uri, onDismiss: () -> Unit) {
        val facts = rememberFacts(uri)
        Sheet("Информация о файле", onDismiss) {
            if (facts == null) {
                Loading()
                return@Sheet
            }
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    facts.details.forEach { (k, v) ->
                        Column {
                            Text(k, color = TextDim, style = MaterialTheme.typography.labelMedium)
                            Text(v, color = Color.White, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
            StartButton("Закрыть", onClick = onDismiss)
        }
    }
}
