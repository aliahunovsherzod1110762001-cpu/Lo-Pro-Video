package com.lopro.video

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Keeps the current project in the app's private storage, so an unfinished edit
 * survives closing the app or the phone restarting. Only references to the user's
 * files and the edit settings are stored, never the media itself.
 */
object ProjectStore {
    private const val FILE = "project.json"
    private const val VERSION = 1

    fun save(context: Context, p: Project) {
        try {
            val file = File(context.filesDir, FILE)
            if (p.videos.isEmpty() && p.audios.isEmpty()) {
                file.delete()
                return
            }
            val tmp = File(context.filesDir, "$FILE.tmp")
            tmp.writeText(toJson(p).toString())
            tmp.renameTo(file)
        } catch (_: Exception) {
        }
    }

    fun load(context: Context): Project? = try {
        val file = File(context.filesDir, FILE)
        if (file.exists()) fromJson(JSONObject(file.readText())) else null
    } catch (_: Exception) {
        null
    }

    /** Drops clips whose files were deleted or can no longer be opened. Returns the cleaned project and how many were dropped. */
    fun withoutMissingFiles(context: Context, p: Project): Pair<Project, Int> {
        val ok = HashMap<Uri, Boolean>()
        fun available(uri: Uri) = ok.getOrPut(uri) {
            try {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
            } catch (_: Exception) {
                false
            }
        }
        val videos = p.videos.filter { available(it.uri) }
        val audios = p.audios.filter { available(it.uri) }
        val dropped = p.videos.size - videos.size + p.audios.size - audios.size
        return p.copy(videos = videos, audios = audios) to dropped
    }

    private fun toJson(p: Project) = JSONObject().apply {
        put("version", VERSION)
        put("aspect", p.aspect.name)
        put("fill", p.fill)
        put("filter", p.filter.name)
        put("brightness", p.adjust.brightness.toDouble())
        put("contrast", p.adjust.contrast.toDouble())
        put("saturation", p.adjust.saturation.toDouble())
        put("videos", JSONArray().apply {
            p.videos.forEach { c ->
                put(JSONObject().apply {
                    put("id", c.id)
                    put("uri", c.uri.toString())
                    put("name", c.name)
                    put("sourceMs", c.sourceMs)
                    put("width", c.width)
                    put("height", c.height)
                    put("hasAudio", c.hasAudio)
                    put("inMs", c.inMs)
                    put("outMs", c.outMs)
                    put("speed", c.speed.toDouble())
                    put("volume", c.volume.toDouble())
                    put("audioDetached", c.audioDetached)
                })
            }
        })
        put("audios", JSONArray().apply {
            p.audios.forEach { a ->
                put(JSONObject().apply {
                    put("id", a.id)
                    put("uri", a.uri.toString())
                    put("name", a.name)
                    put("sourceMs", a.sourceMs)
                    put("sourceHasVideo", a.sourceHasVideo)
                    put("inMs", a.inMs)
                    put("outMs", a.outMs)
                    put("startMs", a.startMs)
                    put("volume", a.volume.toDouble())
                })
            }
        })
    }

    private fun fromJson(o: JSONObject): Project {
        val videos = o.optJSONArray("videos") ?: JSONArray()
        val audios = o.optJSONArray("audios") ?: JSONArray()
        return Project(
            videos = (0 until videos.length()).map { i ->
                val c = videos.getJSONObject(i)
                VideoClip(
                    id = c.getLong("id"),
                    uri = Uri.parse(c.getString("uri")),
                    name = c.optString("name"),
                    sourceMs = c.getLong("sourceMs"),
                    width = c.optInt("width"),
                    height = c.optInt("height"),
                    hasAudio = c.optBoolean("hasAudio", true),
                    inMs = c.getLong("inMs"),
                    outMs = c.getLong("outMs"),
                    speed = c.optDouble("speed", 1.0).toFloat(),
                    volume = c.optDouble("volume", 1.0).toFloat(),
                    audioDetached = c.optBoolean("audioDetached", false)
                )
            },
            audios = (0 until audios.length()).map { i ->
                val a = audios.getJSONObject(i)
                AudioClip(
                    id = a.getLong("id"),
                    uri = Uri.parse(a.getString("uri")),
                    name = a.optString("name"),
                    sourceMs = a.getLong("sourceMs"),
                    sourceHasVideo = a.optBoolean("sourceHasVideo", false),
                    inMs = a.getLong("inMs"),
                    outMs = a.getLong("outMs"),
                    startMs = a.getLong("startMs"),
                    volume = a.optDouble("volume", 1.0).toFloat()
                )
            },
            aspect = runCatching { Aspect.valueOf(o.optString("aspect")) }.getOrDefault(Aspect.R9_16),
            fill = o.optBoolean("fill", false),
            filter = runCatching { FilterPreset.valueOf(o.optString("filter")) }.getOrDefault(FilterPreset.NONE),
            adjust = Adjust(
                brightness = o.optDouble("brightness", 0.0).toFloat(),
                contrast = o.optDouble("contrast", 0.0).toFloat(),
                saturation = o.optDouble("saturation", 0.0).toFloat()
            )
        )
    }
}
