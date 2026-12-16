package com.aiotvlauncher.data.music

import android.util.Base64
import com.aiotvlauncher.data.providers.LyricLine
import com.aiotvlauncher.data.providers.MusicTrack
import com.aiotvlauncher.data.tvbox.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.zip.Inflater

/**
 * 酷我音乐公开接口纯 Kotlin 客户端（净室原创实现，兼容 Android 5.0+）：
 * - 提供免登录全曲库搜歌、热搜词、30+ 官方排行榜、推荐歌单（热门/最新）、歌单详情、
 *   500px 封面地址补全与官方 lrcx 逐字/双语歌词解码；
 * - 生成的曲目统一采用 `kw:<songId>` 稳定主键，使洛雪脚本的 `kw` 平台（命中率与无损率最高）
 *   能够直接高速取流，彻底摆脱单一网易云版权受限与错误回退 B 站视频的问题。
 */
object KuwoMusicEngine {

    const val ID_PREFIX = "kw:"
    const val SOURCE_KEY = "builtin-kuwo"

    private const val UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
    private val HEADERS = mapOf(
        "User-Agent" to UA,
        "Referer" to "http://www.kuwo.cn/",
    )

    data class BoardItem(
        val id: String,
        val name: String,
        val cover: String? = null,
        val info: String = "",
    )

    data class PlaylistItem(
        val id: String,
        val name: String,
        val cover: String? = null,
        val songCount: Int = 0,
        val playCount: Long = 0L,
        val creator: String = "",
        val desc: String = "",
    )

    data class CollectionDetail(
        val title: String,
        val cover: String? = null,
        val desc: String = "",
        val songs: List<MusicTrack>,
    )

    val FALLBACK_BOARDS: List<BoardItem> = listOf(
        BoardItem("93", "酷我飙升榜", info = "每日更新"),
        BoardItem("17", "酷我新歌榜", info = "最新上架"),
        BoardItem("16", "酷我热歌榜", info = "全网热播"),
        BoardItem("158", "抖音热歌榜", info = "热门短视频"),
        BoardItem("145", "怀旧金曲榜", info = "经典回味"),
        BoardItem("22", "欧美热门榜", info = "全球流行"),
        BoardItem("26", "影视金曲榜", info = "OST 精选"),
        BoardItem("284", "酷我热评榜", info = "口碑推荐"),
    )

    fun isKuwoId(id: String): Boolean = id.startsWith(ID_PREFIX)

    fun extractSongId(id: String): String =
        id.removePrefix(ID_PREFIX).removePrefix("MUSIC_").trim()

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    suspend fun searchSongs(
        query: String,
        page: Int = 0,
        limit: Int = 30,
        sourceKey: String = SOURCE_KEY,
    ): List<MusicTrack> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext emptyList()
        val url = "http://search.kuwo.cn/r.s?client=kt&all=${enc(q)}&pn=$page&rn=$limit" +
            "&uid=794762570&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1&newver=1&ft=music" +
            "&cluster=0&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1&issubtitle=1"
        val body = Http.getText(url, timeoutMs = 10_000, headers = HEADERS)
        val arr = runCatching { JSONObject(body).optJSONArray("abslist") }.getOrNull()
            ?: return@withContext emptyList()
        parseSongsArray(arr, sourceKey)
    }

    suspend fun hotWords(): List<String> = withContext(Dispatchers.IO) {
        val url = "http://hotword.kuwo.cn/hotword.s?prod=kwplayer_ar_9.2.2.1&corp=kuwo&pcmp4=1" +
            "&kwname=popup_mobile&ver=kwplayer_ar_9.2.2.1&vipver=1&mode=manifests&uid=794762570" +
            "&mobi=1&issubtitle=1&show_copyright_off=1&newver=1"
        val raw = runCatching { Http.requestAnySync(url, headers = HEADERS, timeoutMs = 8_000) }.getOrNull()
            ?: return@withContext MUSIC_HOT_WORDS
        val text = String(raw.body, Charsets.UTF_8)
        if (!text.startsWith("TEXT=")) return@withContext MUSIC_HOT_WORDS
        val words = text.removePrefix("TEXT=")
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() && it != "TEXT" }
            .distinct()
            .take(18)
            .toList()
        words.ifEmpty { MUSIC_HOT_WORDS }
    }

    suspend fun leaderboards(): List<BoardItem> = withContext(Dispatchers.IO) {
        val url = "http://qukudata.kuwo.cn/q.k?op=query&cont=tree&node=2&pn=0&rn=200&fmt=json&level=2"
        val body = runCatching { Http.getText(url, timeoutMs = 10_000, headers = HEADERS) }.getOrNull()
            ?: return@withContext FALLBACK_BOARDS
        val arr = runCatching { JSONObject(body).optJSONArray("child") }.getOrNull()
            ?: return@withContext FALLBACK_BOARDS
        val list = ArrayList<BoardItem>(arr.length())
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            if (row.optString("source") != "1") continue
            val id = row.optString("sourceid").trim()
            if (id.toLongOrNull() == null) continue
            val name = row.optString("name").ifBlank { row.optString("disname") }.trim()
            if (name.isBlank()) continue
            val pic = row.optString("pic").trim().takeIf { it.startsWith("http") }
            list += BoardItem(id = id, name = name, cover = pic, info = row.optString("info").trim())
        }
        list.ifEmpty { FALLBACK_BOARDS }
    }

    suspend fun boardSongs(
        boardId: String,
        page: Int = 0,
        limit: Int = 60,
        sourceKey: String = SOURCE_KEY,
    ): CollectionDetail = withContext(Dispatchers.IO) {
        val url = "http://kbangserver.kuwo.cn/ksong.s?from=pc&fmt=json&pn=$page&rn=$limit" +
            "&type=bang&data=content&id=${enc(boardId)}&show_copyright_off=0&pcmp4=1&isbang=1"
        val root = JSONObject(Http.getText(url, timeoutMs = 10_000, headers = HEADERS))
        val songs = parseSongsArray(root.optJSONArray("musiclist"), sourceKey)
        val rawPic = root.optString("v9_pic2").ifBlank { root.optString("pic") }.trim()
        val cover = rawPic.takeIf { it.startsWith("http") }?.replace("/120/", "/500/")
        val title = root.optString("name").ifBlank { root.optString("leader") }
            .ifBlank { FALLBACK_BOARDS.firstOrNull { it.id == boardId }?.name ?: "排行榜" }
        CollectionDetail(
            title = title,
            cover = cover,
            desc = root.optString("info").trim(),
            songs = songs,
        )
    }

    suspend fun recommendPlaylists(
        order: String = "hot",
        page: Int = 1,
        limit: Int = 24,
    ): List<PlaylistItem> = withContext(Dispatchers.IO) {
        val url = "http://wapi.kuwo.cn/api/pc/classify/playlist/getRcmPlayList?loginUid=0&loginSid=0" +
            "&appUid=76039576&pn=$page&rn=$limit&order=${enc(order)}"
        val body = runCatching { Http.getText(url, timeoutMs = 10_000, headers = HEADERS) }.getOrNull()
            ?: return@withContext emptyList()
        val rows = runCatching {
            JSONObject(body).optJSONObject("data")?.optJSONArray("data")
        }.getOrNull() ?: return@withContext emptyList()
        val out = ArrayList<PlaylistItem>(rows.length())
        for (i in 0 until rows.length()) {
            val r = rows.optJSONObject(i) ?: continue
            val id = r.optString("id").trim()
            if (id.isBlank()) continue
            out += PlaylistItem(
                id = id,
                name = r.optString("name").trim().ifBlank { "推荐歌单" },
                cover = r.optString("img").trim().takeIf { it.startsWith("http") },
                songCount = r.optString("total").toIntOrNull() ?: 0,
                playCount = r.optString("listencnt").toLongOrNull() ?: 0L,
                creator = r.optString("uname").trim(),
                desc = r.optString("desc").trim().take(100),
            )
        }
        out
    }

    suspend fun searchPlaylists(query: String, page: Int = 0, limit: Int = 24): List<PlaylistItem> =
        withContext(Dispatchers.IO) {
            val q = query.trim()
            if (q.isEmpty()) return@withContext emptyList()
            val url = "http://search.kuwo.cn/r.s?client=kt&all=${enc(q)}&pn=$page&rn=$limit" +
                "&uid=794762570&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1&newver=1" +
                "&ft=playlist&cluster=0&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1"
            val body = runCatching { Http.getText(url, timeoutMs = 10_000, headers = HEADERS) }.getOrNull()
                ?: return@withContext emptyList()
            val rows = runCatching { JSONObject(body).optJSONArray("abslist") }.getOrNull()
                ?: return@withContext emptyList()
            val out = ArrayList<PlaylistItem>(rows.length())
            for (i in 0 until rows.length()) {
                val r = rows.optJSONObject(i) ?: continue
                val id = r.optString("playlistid").ifBlank { r.optString("DC_TARGETID") }.trim()
                if (id.isBlank()) continue
                val pic = r.optString("pic").trim().takeIf { it.startsWith("http") }
                    ?: r.optString("hts_pic").trim().takeIf { it.startsWith("http") }
                out += PlaylistItem(
                    id = id,
                    name = decodeHtmlEntities(r.optString("name").trim().ifBlank { "歌单" }),
                    cover = pic,
                    songCount = r.optString("songnum").toIntOrNull() ?: 0,
                    playCount = r.optString("playcnt").toLongOrNull() ?: 0L,
                    creator = decodeHtmlEntities(r.optString("nickname").trim()),
                    desc = decodeHtmlEntities(r.optString("intro").replace("\\n", " ").trim().take(100)),
                )
            }
            out
        }

    suspend fun playlistSongs(
        playlistId: String,
        page: Int = 0,
        limit: Int = 100,
        sourceKey: String = SOURCE_KEY,
    ): CollectionDetail = withContext(Dispatchers.IO) {
        val url = "http://nplserver.kuwo.cn/pl.svc?op=getlistinfo&pid=${enc(playlistId)}&pn=$page&rn=$limit" +
            "&encode=utf8&keyset=pl2012&identity=kuwo&pcmp4=1&vipver=MUSIC_9.0.5.0_W1&newver=1"
        val root = JSONObject(Http.getText(url, timeoutMs = 10_000, headers = HEADERS))
        val songs = parseSongsArray(root.optJSONArray("musiclist"), sourceKey)
        CollectionDetail(
            title = decodeHtmlEntities(root.optString("title").ifBlank { root.optString("name") }.ifBlank { "精选歌单" }),
            cover = root.optString("pic").trim().takeIf { it.startsWith("http") },
            desc = listOfNotNull(
                root.optString("uname").trim().takeIf { it.isNotBlank() }?.let { "创建者：$it" },
                root.optString("info").trim().takeIf { it.isNotBlank() }?.take(80),
            ).joinToString(" · "),
            songs = songs,
        )
    }

    /** 酷我官方免登录 MP3 直链（免费歌曲完整直连，VIP 试听会被 [MusicStreamValidator] 过滤交由洛雪脚本接管）。 */
    suspend fun directPlayUrl(songId: String, quality: String = "320k"): String? = withContext(Dispatchers.IO) {
        val br = when {
            quality.contains("128") -> "128kmp3"
            quality.contains("192") -> "192kmp3"
            else -> "320kmp3"
        }
        val url = "http://antiserver.kuwo.cn/anti.s?type=convert_url&br=${enc(br)}&format=mp3&response=url&rid=MUSIC_${enc(songId)}"
        val resp = runCatching { Http.getText(url, timeoutMs = 6_000, headers = HEADERS).trim() }.getOrNull()
        resp?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
    }

    /** 酷我官方加密歌词（`lrcx`：zlib + Base64 + `yeelion` XOR）解码并解析为统一 [LyricLine] 列表。 */
    suspend fun fetchLyrics(songId: String): List<LyricLine> = withContext(Dispatchers.IO) {
        val url = "http://mlyric.kuwo.cn/mobi.s?f=web&type=lyric&lrcx=1&rid=${enc(songId)}&encode=utf8"
        val raw = runCatching { Http.requestAnySync(url, headers = HEADERS, timeoutMs = 8_000) }.getOrNull()
            ?: return@withContext emptyList()
        val decoded = decodeKuwoLrcx(raw.body) ?: return@withContext emptyList()
        parseKuwoLrcxText(decoded)
    }

    internal fun decodeKuwoLrcx(raw: ByteArray): String? {
        if (raw.size < 20) return null
        val head = String(raw, 0, minOf(raw.size, 16), Charsets.ISO_8859_1).lowercase()
        if (!head.startsWith("tp=content")) return null
        var sep = -1
        for (i in 0..(raw.size - 4)) {
            if (raw[i] == 13.toByte() && raw[i + 1] == 10.toByte() && raw[i + 2] == 13.toByte() && raw[i + 3] == 10.toByte()) {
                sep = i
                break
            }
        }
        if (sep < 0) return null
        val compressed = raw.copyOfRange(sep + 4, raw.size)
        val inflated = runCatching { zlibInflate(compressed) }.getOrNull() ?: return null
        val b64Text = String(inflated, Charsets.ISO_8859_1).trim()
        val cipher = runCatching { Base64.decode(b64Text, Base64.DEFAULT) }.getOrNull() ?: return null
        val key = "yeelion".toByteArray(Charsets.US_ASCII)
        val plain = ByteArray(cipher.size) { idx ->
            (cipher[idx].toInt() xor key[idx % key.size].toInt()).toByte()
        }
        return String(plain, Charsets.UTF_8)
    }

    internal fun parseKuwoLrcxText(raw: String): List<LyricLine> {
        // 清理逐字标签 `<offset,dur>`，保留 `[mm:ss.xx]` 时间戳，同一时间戳的第二行自动合并为翻译
        val cleaned = raw.replace(Regex("<[^>]+>"), "")
        val rawLines = MusicLyric.parse(cleaned)
        if (rawLines.isEmpty()) return emptyList()
        val merged = ArrayList<LyricLine>(rawLines.size)
        for (line in rawLines) {
            val prev = merged.lastOrNull()
            if (prev != null && kotlin.math.abs(prev.timeMs - line.timeMs) <= 60L && prev.translation.isNullOrBlank()) {
                merged[merged.lastIndex] = prev.copy(translation = line.text)
            } else {
                merged += line
            }
        }
        return merged
    }

    private fun zlibInflate(data: ByteArray): ByteArray {
        val inflater = Inflater()
        return try {
            inflater.setInput(data)
            val out = ByteArrayOutputStream(data.size * 2)
            val buf = ByteArray(4096)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n <= 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    internal fun parseSongsArray(arr: JSONArray?, sourceKey: String = SOURCE_KEY): List<MusicTrack> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<MusicTrack>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val rawId = o.optString("MUSICRID").ifBlank { o.optString("rid") }.ifBlank { o.optString("id") }
            val songId = rawId.removePrefix("MUSIC_").trim()
            if (songId.toLongOrNull() == null) continue
            val title = decodeHtmlEntities(
                o.optString("SONGNAME").ifBlank { o.optString("name") }.trim()
            )
            if (title.isBlank()) continue
            val artist = decodeHtmlEntities(
                o.optString("ARTIST").ifBlank { o.optString("artist") }.trim()
            ).replace("&", " / ").ifBlank { null }
            val album = decodeHtmlEntities(
                o.optString("ALBUM").ifBlank { o.optString("album") }.trim()
            ).ifBlank { null }
            // 榜单接口的 `duration` 字段常不准，优先取 `song_duration`
            val durSec = o.optString("song_duration").toLongOrNull()
                ?: o.optString("DURATION").toLongOrNull()
                ?: o.optString("duration").toLongOrNull()
                ?: 0L
            val cover = resolveKuwoCover(o)
            out += MusicTrack(
                id = "$ID_PREFIX$songId",
                title = title,
                artist = artist,
                album = album,
                durationMs = durSec.takeIf { it > 0L }?.times(1000L),
                cover = cover,
                sourceKey = sourceKey,
            )
        }
        return out
    }

    private fun resolveKuwoCover(o: JSONObject): String? {
        val direct = o.optString("hts_MVPIC").ifBlank { o.optString("pic") }
            .ifBlank { o.optString("albumpic") }.trim()
        if (direct.startsWith("http", ignoreCase = true)) {
            return direct.replace("/120/", "/500/").replace("/70/", "/500/")
        }
        val shortPath = o.optString("web_albumpic_short").ifBlank { o.optString("albumpic_short") }.trim()
        if (shortPath.isNotBlank()) {
            val tail = shortPath.substringAfter('/', shortPath)
            return "https://img1.kuwo.cn/star/albumcover/500/$tail"
        }
        val artistPic = o.optString("web_artistpic_short").trim()
        if (artistPic.isNotBlank()) {
            val tail = artistPic.substringAfter('/', artistPic)
            return "https://img1.kuwo.cn/star/starheads/500/$tail"
        }
        return null
    }

    private fun decodeHtmlEntities(s: String): String = s
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
}
