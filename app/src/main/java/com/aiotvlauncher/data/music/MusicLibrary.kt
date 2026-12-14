package com.aiotvlauncher.data.music

import android.content.Context
import android.media.MediaMetadataRetriever
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.providers.MusicTrack
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 音乐本地库：最近播放 + 收藏 + 扫码/本地导入曲目。
 *
 * 为什么不进 Room：这些集合都是小列表，用 prefs 存 JSON 更简单，
 * 也不会牵扯数据库版本迁移。本地音频实体文件放在 `filesDir/music/` 私有目录，
 * 不依赖外部存储权限，随时离线直播。
 */
object MusicLibrary {

    const val LOCAL_SOURCE_KEY = "local:file"

    private const val PREF = "nexttv_music"
    private const val K_RECENT = "recent"
    private const val K_FAV = "favorites"
    private const val K_LOCAL = "local_tracks"
    private const val MAX_RECENT = 60

    var recent by mutableStateOf<List<MusicTrack>>(emptyList())
        private set
    var favorites by mutableStateOf<List<MusicTrack>>(emptyList())
        private set
    var localTracks by mutableStateOf<List<MusicTrack>>(emptyList())
        private set

    @Volatile
    private var app: Context? = null

    fun init(context: Context) {
        if (app != null) return
        synchronized(this) {
            if (app != null) return
            app = context.applicationContext
            val p = context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            recent = decode(p.getString(K_RECENT, null))
            favorites = decode(p.getString(K_FAV, null))
            // 过滤掉磁盘上已不存在的孤儿条目
            localTracks = decode(p.getString(K_LOCAL, null)).filter { t ->
                val path = t.extra?.removePrefix("file://").orEmpty()
                path.isNotBlank() && File(path).isFile
            }
        }
    }

    fun musicDir(context: Context): File =
        File(context.applicationContext.filesDir, "music").apply { if (!exists()) mkdirs() }

    /**
     * 将已落盘的音频文件（MP3/FLAC/M4A/WAV/OGG/AAC/OPUS 等）登记到「音乐 → 本地音乐」，
     * 并通过 `MediaMetadataRetriever` 自动提取歌名、歌手、专辑、时长与内嵌封面图。
     */
    fun importLocalAudio(context: Context, file: File, originalName: String = file.name): MusicTrack {
        init(context)
        val dir = musicDir(context)
        val storedFile = if (file.parentFile?.absolutePath == dir.absolutePath) {
            file
        } else {
            File(dir, file.name).also { dst ->
                if (dst.exists()) dst.delete()
                if (!file.renameTo(dst)) {
                    file.copyTo(dst, overwrite = true)
                    file.delete()
                }
            }
        }

        val fallbackBase = originalName.substringBeforeLast('.').ifBlank { storedFile.nameWithoutExtension }
        val (nameArtist, nameTitle) = splitArtistTitle(fallbackBase)

        var metaTitle: String? = null
        var metaArtist: String? = null
        var metaAlbum: String? = null
        var metaDuration: Long? = null
        var coverPath: String? = null

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(storedFile.absolutePath)
            metaTitle = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim()?.ifBlank { null }
            metaArtist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim()?.ifBlank { null }
            metaAlbum = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.trim()?.ifBlank { null }
            metaDuration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0L }
            val art = retriever.embeddedPicture
            if (art != null && art.isNotEmpty()) {
                val coversDir = File(dir, "covers").apply { mkdirs() }
                val coverFile = File(coversDir, "${storedFile.name.hashCode().toUInt().toString(16)}.jpg")
                runCatching { coverFile.writeBytes(art) }
                if (coverFile.isFile) coverPath = "file://${coverFile.absolutePath}"
            }
        } catch (_: Throwable) {
            // 部分特殊封装格式可能提取失败，回退使用文件名解析结果
        } finally {
            runCatching { retriever.release() }
        }

        val track = MusicTrack(
            id = "local:${storedFile.name}",
            title = metaTitle ?: nameTitle,
            artist = metaArtist ?: nameArtist ?: "本地音频",
            album = metaAlbum ?: "扫码传歌",
            durationMs = metaDuration,
            cover = coverPath,
            sourceKey = LOCAL_SOURCE_KEY,
            extra = "file://${storedFile.absolutePath}",
        )
        localTracks = listOf(track) + localTracks.filterNot { it.id == track.id }
        persist()
        return track
    }

    /** 读取同名 `.lrc` 歌词文件（若有）。 */
    fun readSiblingLyric(fileUrl: String): String? {
        val path = fileUrl.removePrefix("file://")
        val audio = File(path)
        if (!audio.isFile) return null
        val lrc = File(audio.parentFile, "${audio.nameWithoutExtension}.lrc")
        if (!lrc.isFile) return null
        return runCatching {
            val bytes = lrc.readBytes()
            com.aiotvlauncher.data.reader.TextCodec.decode(bytes).text
        }.getOrNull()
    }

    fun removeLocalTrack(track: MusicTrack) {
        val ctx = app
        val path = track.extra?.removePrefix("file://").orEmpty()
        if (ctx != null && path.isNotBlank()) {
            val f = File(path)
            if (f.parentFile?.absolutePath == musicDir(ctx).absolutePath) {
                runCatching { f.delete() }
            }
        }
        localTracks = localTracks.filterNot { it.id == track.id }
        persist()
    }

    internal fun splitArtistTitle(raw: String): Pair<String?, String> {
        val clean = raw.trim()
        val sep = listOf(" - ", " – ", " — ").firstOrNull { clean.contains(it) }
        if (sep != null) {
            val left = clean.substringBefore(sep).trim()
            val right = clean.substringAfter(sep).trim()
            if (left.isNotBlank() && right.isNotBlank()) return left to right
        }
        return null to clean
    }

    fun addRecent(track: MusicTrack) {
        // 同一首歌只留最新的一条，插到最前面
        recent = (listOf(track) + recent.filterNot { it.id == track.id }).take(MAX_RECENT)
        persist()
    }

    fun isFavorite(id: String): Boolean = favorites.any { it.id == id }

    /** @return 操作后是否处于收藏态。 */
    fun toggleFavorite(track: MusicTrack): Boolean {
        val had = isFavorite(track.id)
        favorites = if (had) favorites.filterNot { it.id == track.id } else listOf(track) + favorites
        persist()
        return !had
    }

    fun clearRecent() {
        recent = emptyList()
        persist()
    }

    // ───────────────────── JSON ─────────────────────

    private fun decode(raw: String?): List<MusicTrack> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id")
                if (id.isBlank()) return@mapNotNull null
                MusicTrack(
                    id = id,
                    title = o.optString("title"),
                    artist = o.optString("artist").ifBlank { null },
                    album = o.optString("album").ifBlank { null },
                    durationMs = o.optLong("duration", 0L).takeIf { it > 0 },
                    cover = o.optString("cover").ifBlank { null },
                    sourceKey = o.optString("sourceKey").ifBlank { null },
                    extra = o.optString("extra").ifBlank { null },
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun encode(list: List<MusicTrack>): String {
        val arr = JSONArray()
        list.forEach { t ->
            arr.put(
                JSONObject().apply {
                    put("id", t.id)
                    put("title", t.title)
                    put("artist", t.artist.orEmpty())
                    put("album", t.album.orEmpty())
                    put("duration", t.durationMs ?: 0L)
                    put("cover", t.cover.orEmpty())
                    put("sourceKey", t.sourceKey.orEmpty())
                    put("extra", t.extra.orEmpty())
                }
            )
        }
        return arr.toString()
    }

    private fun persist() {
        val ctx = app ?: return
        runCatching {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(K_RECENT, encode(recent))
                .putString(K_FAV, encode(favorites))
                .putString(K_LOCAL, encode(localTracks))
                .apply()
        }
    }
}
