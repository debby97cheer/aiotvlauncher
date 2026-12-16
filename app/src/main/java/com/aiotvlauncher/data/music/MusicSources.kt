package com.aiotvlauncher.data.music

import com.aiotvlauncher.data.bili.BiliApi
import com.aiotvlauncher.data.bili.BiliCdnMode
import com.aiotvlauncher.data.bili.BiliDash
import com.aiotvlauncher.data.bili.BiliSettings
import com.aiotvlauncher.data.bili.BiliVideo
import com.aiotvlauncher.data.bili.BiliWbi
import com.aiotvlauncher.data.js.JsRuntime
import com.aiotvlauncher.data.providers.LyricLine
import com.aiotvlauncher.data.providers.MusicCollection
import com.aiotvlauncher.data.providers.MusicSource
import com.aiotvlauncher.data.providers.MusicTrack
import com.aiotvlauncher.data.providers.ResolvedMusicStream
import com.aiotvlauncher.data.tvbox.Http
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * 内置榜单。id 是网易云歌单 id——洛雪 API 的 `types=playlist` 与网易云直连
 * 都能吃同一批 id，所以两种源可以共用这份清单。
 *
 * 只放"每天都会变"的官方榜，不放人工歌单：官方榜有稳定的更新节奏，
 * 用户打开就能看到新歌，不需要我们自己维护运营。
 */
object MusicCharts {
    val all: List<MusicChart> = listOf(
        MusicChart("3778678", "热歌榜", "当下最多人在听"),
        MusicChart("3779629", "新歌榜", "最新上架"),
        MusicChart("19723756", "飙升榜", "24 小时飙升"),
        MusicChart("2884035", "原创榜", "独立与原创"),
    )
}

/** 搜索建议：电视上打字很累，给几个一键可点的热词。 */
val MUSIC_HOT_WORDS = listOf(
    "华语流行", "粤语经典", "欧美热单", "纯音乐", "古风", "摇滚", "电子", "民谣",
)

private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

internal fun jarr(v: Any?): JSONArray? = when (v) {
    is JSONArray -> v
    is String -> runCatching { JSONArray(v) }.getOrNull()
    else -> null
}

internal fun jobj(v: Any?): JSONObject? = v as? JSONObject

/**
 * 洛雪 / GD Studio 在线 API 源。
 *
 * 两种协议靠 `api.php` 判断：带 `api.php` 的是 GD 风格（types= 参数），
 * 否则按洛雪标准（路径式）。两种都返回 JSON，字段名高度重合，
 * 所以解析共用一套 [parseTrack]。
 */
class LxMusicSource(private val def: MusicSourceDef) : MusicSource {

    override val key: String = def.key
    override val label: String = def.name

    private val isGd: Boolean = def.kind == MusicSourceKind.GD ||
        def.url.contains("api.php", ignoreCase = true)

    private val origin: String = runCatching {
        val u = java.net.URI(def.url)
        "${u.scheme}://${u.host}/"
    }.getOrDefault("https://music.gdstudio.xyz/")

    private val headers = mapOf(
        // GD 站有 WAF：没有浏览器 UA + Referer 会直接返回 503（实测）。
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36",
        "Referer" to origin,
        "Accept" to "application/json, text/plain, */*",
    )

    private val coverCache = ConcurrentHashMap<String, String>()

    private suspend fun get(url: String): String =
        Http.getText(url, timeoutMs = 12_000, headers = headers)

    private fun gd(types: String, vararg params: Pair<String, String>): String {
        val sb = StringBuilder(def.url)
        sb.append(if (def.url.contains('?')) '&' else '?')
        sb.append("types=").append(types)
        if (types != "playlist") sb.append("&source=").append(enc(def.upstream))
        params.forEach { (k, v) -> sb.append('&').append(k).append('=').append(enc(v)) }
        return sb.toString()
    }

    override suspend fun test(): Result<String> = runCatching {
        val list = search("周杰伦", 1)
        if (list.isEmpty()) error("接口无返回（可能是地址失效或被限流）")
        "连接正常，搜索到 ${list.size} 首"
    }

    override suspend fun search(query: String, page: Int, type: String): List<MusicTrack> {
        if (query.isBlank()) return emptyList()
        val url = if (isGd) {
            gd("search", "name" to query, "count" to "30", "pages" to page.toString())
        } else {
            "${def.url}/search?keywords=${enc(query)}&page=$page&limit=30"
        }
        val text = get(url)
        val root = runCatching { JSONArray(text) }.getOrNull()
            ?: runCatching { JSONObject(text) }.getOrNull()
            ?: return emptyList()
        val arr = when (root) {
            is JSONArray -> root
            is JSONObject -> firstArray(root, "data", "result", "songs", "list")
            else -> null
        } ?: return emptyList()

        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { parseTrack(it) }
        }
    }

    /** 在常见包装层里找出曲目数组：`{data:[...]}` / `{result:{songs:[...]}}` 都要认。 */
    private fun firstArray(root: JSONObject, vararg keys: String): JSONArray? {
        for (k in keys) {
            root.optJSONArray(k)?.let { return it }
            val o = root.optJSONObject(k)
            if (o != null) {
                for (k2 in keys) o.optJSONArray(k2)?.let { return it }
            }
        }
        return null
    }

    /**
     * 兼容两套字段命名：
     * - 洛雪/GD 的 search 用长名（artist / album / duration）
     * - GD 的 playlist 直接透传网易云原始 JSON，用短名（ar / al / dt）
     *
     * 少认一套的表现是"榜单里全是未知歌手、没有时长"——装机验证时就是这么暴露的。
     */
    private fun parseTrack(o: JSONObject): MusicTrack? {
        val id = o.optString("id").ifBlank { o.optString("songmid") }.ifBlank { return null }
        val name = o.optString("name").ifBlank { o.optString("title") }.ifBlank { return null }

        val artist: String? = when (val a = o.opt("artist") ?: o.opt("artists") ?: o.opt("ar") ?: o.opt("singer")) {
            is JSONArray -> (0 until a.length()).mapNotNull { idx ->
                when (val item = a.opt(idx)) {
                    is String -> item
                    is JSONObject -> item.optString("name").ifBlank { null }
                    else -> null
                }
            }.joinToString("/").ifBlank { null }
            is String -> a.ifBlank { null }
            else -> null
        }

        val albumObj = o.opt("album") ?: o.opt("al")
        val album: String? = when (albumObj) {
            is JSONObject -> albumObj.optString("name").ifBlank { null }
            is String -> albumObj.ifBlank { null }
            else -> o.optString("albumName").ifBlank { null }
        }

        val picId = o.optString("pic_id").ifBlank { o.optString("pic") }.ifBlank { id }
        val urlId = o.optString("url_id").ifBlank { id }
        val lyricId = o.optString("lyric_id").ifBlank { id }

        val duration = listOf("duration", "dt", "interval").firstNotNullOfOrNull { key ->
            val raw = o.optLong(key, 0L)
            if (raw > 0) (if (key == "interval") raw * 1000 else raw) else null
        }

        // 部分实现直接把图片地址塞在 cover / picUrl 里，能直接用就不用再打图片接口
        val directCover = o.optString("cover").ifBlank { o.optString("picUrl") }
            .ifBlank { (albumObj as? JSONObject)?.optString("picUrl").orEmpty() }
            .takeIf { it.startsWith("http") }

        return MusicTrack(
            id = id,
            title = name,
            artist = artist,
            album = album,
            durationMs = duration,
            cover = directCover,
            sourceKey = def.key,
            // extra 里存三个 id：播放/歌词/封面各自可能要不同的 id（GD 就是如此）
            extra = "$picId|$urlId|$lyricId",
        )
    }

    private fun parts(track: MusicTrack): Triple<String, String, String> {
        val p = track.extra.orEmpty().split('|')
        return Triple(p.getOrElse(0) { track.id }, p.getOrElse(1) { track.id }, p.getOrElse(2) { track.id })
    }

    override suspend fun collections(): List<MusicCollection> = MusicCharts.all.map {
        MusicCollection(
            id = it.id,
            title = it.title,
            desc = it.subtitle,
            sourceKey = def.key,
        )
    }

    override suspend fun tracks(collection: MusicCollection): List<MusicTrack> {
        val url = if (isGd) gd("playlist", "id" to collection.id)
        else "${def.url}/playlist?id=${enc(collection.id)}"
        val root = JSONObject(get(url))
        val pl = root.optJSONObject("playlist") ?: root.optJSONObject("result") ?: root
        val arr = pl.optJSONArray("tracks")
            ?: pl.optJSONObject("playlist")?.optJSONArray("tracks")
            ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { parseTrack(it) }
        }
    }

    override suspend fun resolve(track: MusicTrack): String? {
        val (_, urlId, _) = parts(track)
        return runCatching {
            val url = if (isGd) gd("url", "id" to urlId, "br" to "320")
            else "${def.url}/song/url?id=${enc(urlId)}&br=320"
            val root = JSONObject(get(url))
            root.optString("url").takeIf { it.startsWith("http") }
                ?: root.optJSONArray("data")?.optJSONObject(0)?.optString("url")?.takeIf { it.startsWith("http") }
        }.getOrNull()
    }

    override suspend fun cover(track: MusicTrack): String? {
        track.cover?.let { return it }
        coverCache[track.id]?.let { return it }
        val (picId, _, _) = parts(track)
        val url = runCatching {
            if (isGd) gd("pic", "id" to picId, "size" to "500")
            else "${def.url}/pic?id=${enc(picId)}"
        }.getOrNull() ?: return null
        val cover = runCatching {
            val root = JSONObject(get(url))
            root.optString("url").takeIf { it.startsWith("http") }
                ?: root.optJSONArray("data")?.optJSONObject(0)?.optString("url")?.takeIf { it.startsWith("http") }
        }.getOrNull() ?: return null
        coverCache[track.id] = cover
        return cover
    }

    override suspend fun lyric(track: MusicTrack): List<LyricLine> {
        val (_, _, lyricId) = parts(track)
        return runCatching {
            val url = if (isGd) gd("lyric", "id" to lyricId)
            else "${def.url}/lyric?id=${enc(lyricId)}"
            val root = JSONObject(get(url))
            val raw = root.optString("lyric").ifBlank {
                root.optJSONObject("lrc")?.optString("lyric").orEmpty()
            }
            MusicLyric.parse(raw)
        }.getOrElse { emptyList() }
    }
}

/**
 * 网易云试听拦截器：未登录或非会员请求 VIP 曲目时，官方接口仍会返回 200 + 30 秒试听 MP3
 * （带 `freeTrialInfo` 对象或返回时长远短于原曲）。拦截掉这类试听流，避免它抢占真实音源。
 */
internal object NeteaseTrialFilter {
    fun isTrialPreview(item: JSONObject?, expectedDurationMs: Long?): Boolean {
        if (item == null) return false
        val trial = item.opt("freeTrialInfo")
        if (trial != null && trial != JSONObject.NULL) {
            val s = trial.toString().trim()
            if (s.isNotEmpty() && !s.equals("null", ignoreCase = true) && s != "{}") return true
        }
        val returnedMs = item.optLong("time", 0L)
        if (expectedDurationMs != null && expectedDurationMs >= 60_000L && returnedMs in 1L..45_000L) {
            return true
        }
        return false
    }
}

/**
 * 网易云官方接口直连。
 *
 * 优点：不依赖任何第三方代理服务，域名直连可用。
 * 缺点：无登录态，VIP / 独家曲目 `song/enhance/player/url` 会返回 `url: null`，
 * 这时 [resolve] 返回 null，播放器会跳过并提示——不会假装能放却卡死在这里。
 */
class NeteaseMusicSource(private val def: MusicSourceDef) : MusicSource {

    override val key: String = def.key
    override val label: String = def.name

    private val base get() = def.url.trimEnd('/').ifBlank { "https://music.163.com" }

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36",
        "Referer" to "$base/",
    )

    private suspend fun get(path: String): String =
        Http.getText("$base$path", timeoutMs = 12_000, headers = headers)

    override suspend fun test(): Result<String> = runCatching {
        val list = search("周杰伦", 1)
        if (list.isEmpty()) error("接口无返回")
        "连接正常，搜索到 ${list.size} 首"
    }

    override suspend fun search(query: String, page: Int, type: String): List<MusicTrack> {
        if (query.isBlank()) return emptyList()
        val offset = (page - 1) * 30
        val root = JSONObject(
            get("/api/search/get?s=${enc(query)}&type=1&limit=30&offset=$offset")
        )
        val arr = root.optJSONObject("result")?.optJSONArray("songs") ?: return emptyList()
        val ids = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("id") }
        // 搜索结果里只有 picId 没有 picUrl，批量补一次详情才能拿到封面
        val pics = fetchDetails(ids)
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id")
            val d = pics[id]
            MusicTrack(
                id = id,
                title = o.optString("name"),
                artist = o.optJSONArray("artists")?.let { a ->
                    (0 until a.length()).joinToString("/") { a.optJSONObject(it)?.optString("name").orEmpty() }
                }?.ifBlank { null },
                album = o.optJSONObject("album")?.optString("name")?.ifBlank { null },
                durationMs = d?.second ?: o.optLong("duration").takeIf { it > 0 },
                cover = d?.first,
                sourceKey = def.key,
            )
        }
    }

    /** ids → (封面 URL, 时长)。一次请求最多 100 个 id，这里固定 30 个，够用。 */
    private suspend fun fetchDetails(ids: List<String>): Map<String, Pair<String?, Long?>> {
        if (ids.isEmpty()) return emptyMap()
        val json = ids.joinToString(",") { it }
        return runCatching {
            val root = JSONObject(get("/api/song/detail?ids=${enc("[$json]")}"))
            val arr = root.optJSONArray("songs") ?: return emptyMap()
            (0 until arr.length()).mapNotNull { i ->
                val s = arr.optJSONObject(i) ?: return@mapNotNull null
                s.optString("id") to (s.optJSONObject("album")?.optString("picUrl") to s.optLong("duration"))
            }.toMap()
        }.getOrDefault(emptyMap())
    }

    override suspend fun collections(): List<MusicCollection> = MusicCharts.all.map {
        MusicCollection(id = it.id, title = it.title, desc = it.subtitle, sourceKey = def.key)
    }

    override suspend fun tracks(collection: MusicCollection): List<MusicTrack> {
        val root = JSONObject(get("/api/playlist/detail?id=${enc(collection.id)}"))
        val res = root.optJSONObject("result") ?: return emptyList()
        val arr = res.optJSONArray("tracks") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            MusicTrack(
                id = o.optString("id"),
                title = o.optString("name"),
                artist = o.optJSONArray("artists")?.let { a ->
                    (0 until a.length()).joinToString("/") { a.optJSONObject(it)?.optString("name").orEmpty() }
                }?.ifBlank { null },
                album = o.optJSONObject("album")?.optString("name")?.ifBlank { null },
                durationMs = o.optLong("duration").takeIf { it > 0 },
                cover = o.optJSONObject("album")?.optString("picUrl"),
                sourceKey = def.key,
            )
        }
    }

    override suspend fun resolve(track: MusicTrack): String? = resolveStream(track)?.url

    override suspend fun resolveStream(track: MusicTrack): ResolvedMusicStream? {
        // 已扫码登录时先走 weapi：能拿到更高音质 / 会员无损。
        // 失败（风控、无版权、凭证过期）再回退公开接口。
        if (NeteaseStore.isLoggedIn) {
            NeteaseAuth.songUrl(track.id)?.let {
                return ResolvedMusicStream(
                    url = it,
                    headers = headers + ("Cookie" to NeteaseStore.cookieHeader()),
                    qualityLabel = "网易云会员",
                )
            }
        }
        val pcHeaders = headers + ("Cookie" to "os=pc; appver=2.9.7")
        val v1Root = runCatching {
            JSONObject(
                Http.getText(
                    "$base/api/song/enhance/player/url/v1?ids=${enc("[${track.id}]")}&level=exhigh&encodeType=mp3",
                    timeoutMs = 4_500,
                    totalBudgetMs = 4_500,
                    headers = pcHeaders,
                )
            )
        }.getOrNull()
        val v1Item = v1Root?.optJSONArray("data")?.optJSONObject(0)
        val v1Url = v1Item?.optString("url")?.takeIf { it.startsWith("http") }
        if (!v1Url.isNullOrBlank()) {
            // 拦截 VIP 30 秒试听片段，返回 null 交由洛雪音源 / B 站完整音频接管
            if (NeteaseTrialFilter.isTrialPreview(v1Item, track.durationMs)) return null
            return ResolvedMusicStream(v1Url, headers, "网易云 320K")
        }
        // v1 已明确返回有效 JSON 且 url 为空（VIP / 版权受限），无需再耗时重复请求旧版接口
        if (v1Root != null && v1Root.optInt("code", -1) == 200) {
            return null
        }
        val legacyItem = runCatching {
            val root = JSONObject(
                Http.getText(
                    "$base/api/song/enhance/player/url?ids=${enc("[${track.id}]")}&br=320000",
                    timeoutMs = 4_500,
                    totalBudgetMs = 4_500,
                    headers = headers,
                )
            )
            root.optJSONArray("data")?.optJSONObject(0)
        }.getOrNull()
        val legacyUrl = legacyItem?.optString("url")?.takeIf { it.startsWith("http") }
        if (!legacyUrl.isNullOrBlank() && NeteaseTrialFilter.isTrialPreview(legacyItem, track.durationMs)) {
            return null
        }
        return legacyUrl?.let { ResolvedMusicStream(it, headers, "网易云直连") }
    }

    override suspend fun lyric(track: MusicTrack): List<LyricLine> = runCatching {
        val root = JSONObject(get("/api/song/lyric?id=${enc(track.id)}&lv=1&kv=1&tv=-1"))
        val main = root.optJSONObject("lrc")?.optString("lyric").orEmpty()
        val trans = root.optJSONObject("tlyric")?.optString("lyric").orEmpty()
        MusicLyric.parse(main, trans)
    }.getOrElse { emptyList() }
}

/** 清理 B 站视频标题中的音质/MV/画质装饰词，便于匹配歌词或跨源检索。 */
internal fun cleanBiliTitle(raw: String): String = raw
    .replace(Regex("[【\\[].*?[】\\]]"), " ")
    .replace(Regex("（.*?）|\\(.*?\\)"), " ")
    .replace("《", " ")
    .replace("》", " ")
    .replace(Regex("(?i)\\b(hi-?res|flac|mv|pv|4k|1080p|60fps|live|official)\\b"), " ")
    .replace(Regex("无损音质|高清音质|超清|完整版|歌词版|纯享版|官方版"), " ")
    .replace(Regex("\\s+"), " ")
    .trim()

internal data class BiliAudioCandidate(
    val id: Int,
    val bandwidth: Long,
    val mimeType: String,
    val baseUrl: String,
    val backupUrls: List<String> = emptyList(),
)

/** 纯函数 B 站 DASH 音轨挑选器：过滤 PCDN 边缘慢节点并按音质偏好挑选最稳音频流。 */
internal object BiliMusicAudioSelector {

    fun parseDashCandidates(dash: JSONObject): List<BiliAudioCandidate> {
        val out = mutableListOf<BiliAudioCandidate>()
        fun addObj(o: JSONObject?) {
            if (o == null) return
            val base = o.optString("baseUrl").ifBlank { o.optString("base_url") }
            if (base.isBlank()) return
            val backupsArr = o.optJSONArray("backupUrl") ?: o.optJSONArray("backup_url")
            val backups = (0 until (backupsArr?.length() ?: 0)).mapNotNull { j ->
                backupsArr?.optString(j)?.takeIf { it.startsWith("http") }
            }
            out += BiliAudioCandidate(
                id = o.optInt("id"),
                bandwidth = o.optLong("bandwidth"),
                mimeType = o.optString("mimeType", "audio/mp4"),
                baseUrl = base,
                backupUrls = backups,
            )
        }

        val audioArr = dash.optJSONArray("audio")
        if (audioArr != null) {
            for (i in 0 until audioArr.length()) addObj(audioArr.optJSONObject(i))
        }
        val flac = dash.optJSONObject("flac")
        when (val inner = flac?.opt("audio")) {
            is JSONObject -> addObj(inner)
            is JSONArray -> for (i in 0 until inner.length()) addObj(inner.optJSONObject(i))
        }
        return out
    }

    /** 选出最佳音轨与可读清晰度标签；默认避开老旧盒子不支持的杜比 30250。 */
    fun pickAudio(
        candidates: List<BiliAudioCandidate>,
        preferLossless: Boolean,
        preferStandardLow: Boolean = false,
        cdnMode: BiliCdnMode = BiliCdnMode.NO_PCDN,
    ): Pair<String, String>? {
        if (candidates.isEmpty()) return null
        val standard = candidates.filter { it.id != 30250 }
        val pool = if (standard.isNotEmpty()) standard else candidates

        val chosen = when {
            preferStandardLow -> pool.firstOrNull { it.id == 30232 }
                ?: pool.minByOrNull { it.bandwidth.takeIf { bw -> bw > 0 } ?: Long.MAX_VALUE }
            preferLossless -> pool.firstOrNull { it.id == 30251 }
                ?: pool.firstOrNull { it.id == 30280 }
                ?: pool.maxByOrNull { it.bandwidth }
            else -> pool.firstOrNull { it.id == 30280 }
                ?: pool.filter { it.id != 30251 }.maxByOrNull { it.bandwidth }
                ?: pool.maxByOrNull { it.bandwidth }
        } ?: return null

        val url = pickStableUrl(chosen.baseUrl, chosen.backupUrls, cdnMode)
        if (url.isBlank()) return null
        val label = when {
            chosen.id == 30251 -> "Hi-Res FLAC"
            chosen.id == 30280 || chosen.bandwidth >= 160_000 -> "B站 192K"
            chosen.id == 30232 || chosen.bandwidth >= 90_000 -> "B站 132K"
            else -> "B站 64K"
        }
        return url to label
    }

    fun pickStableUrl(
        baseUrl: String,
        backupUrls: List<String>,
        cdnMode: BiliCdnMode = BiliCdnMode.NO_PCDN,
    ): String {
        val candidates = (listOf(baseUrl) + backupUrls).filter { it.startsWith("http") }
        if (candidates.isEmpty()) return ""
        val nonPcdn = candidates.firstOrNull {
            val l = it.lowercase()
            ".mcdn." !in l && "szbdyd.com" !in l && "pcdn" !in l && "mountaintoys.cn" !in l
        }
        val primary = nonPcdn ?: candidates.first()
        return BiliDash.applyCdn(primary, candidates, cdnMode)
    }
}

/**
 * B 站音频源（参考 `zbl201054/rad-music` 的 `BiliSource`）。
 *
 * 搜索直接命中海量音乐 MV / Live / 翻唱 / Hi-Res 音频投稿，通过 `/x/player/wbi/playurl?fnval=4048`
 * 提取纯音频 DASH 轨道（优先非 PCDN `*.bilivideo.com` 节点，必要时回退 `fnval=0` MP4 直链），
 * 并把包含 `Referer: https://www.bilibili.com/` 的防盗链请求头透传给播放器。
 */
class BiliMusicSource(private val def: MusicSourceDef) : MusicSource {

    override val key: String = def.key
    override val label: String = def.name

    private val base get() = def.url.trimEnd('/').ifBlank { "https://api.bilibili.com" }

    override suspend fun test(): Result<String> = runCatching {
        val list = search("周杰伦", 1)
        if (list.isEmpty()) error("B 站音乐搜索无返回（可尝试刷新访客凭证）")
        "连接正常，B 站音频搜到 ${list.size} 首"
    }

    override suspend fun search(query: String, page: Int, type: String): List<MusicTrack> {
        if (query.isBlank()) return emptyList()
        BiliApi.warmup()
        val videos = BiliApi.searchAdvanced(query, page = page)
        return videos.toMusicTracks()
    }

    override suspend fun collections(): List<MusicCollection> = MusicCharts.all.map {
        MusicCollection(id = it.id, title = it.title, desc = it.subtitle, sourceKey = def.key)
    }

    override suspend fun tracks(collection: MusicCollection): List<MusicTrack> {
        BiliApi.warmup()
        val rid = when (collection.id) {
            "3778678" -> 3    // 音乐区综合
            "3779629" -> 130  // 音乐综合/新歌
            "19723756" -> 31  // 翻唱热门
            "2884035" -> 28   // 原创音乐
            else -> 3
        }
        val list = runCatching { BiliApi.region(rid, page = 1, size = 30) }
            .getOrElse { emptyList() }
            .ifEmpty { runCatching { BiliApi.region(3, page = 1, size = 30) }.getOrDefault(emptyList()) }
            .ifEmpty { runCatching { BiliApi.searchAdvanced("${collection.title} 音乐", 1) }.getOrDefault(emptyList()) }
        return list.toMusicTracks()
    }

    private fun List<BiliVideo>.toMusicTracks(): List<MusicTrack> =
        filter { it.bvid.startsWith("BV") }.map { v ->
            MusicTrack(
                id = v.bvid,
                title = v.title,
                artist = v.up?.ifBlank { null },
                album = v.region?.ifBlank { null } ?: "B站音频",
                durationMs = v.durationSec.takeIf { it > 0 }?.times(1000L),
                cover = v.cover,
                sourceKey = def.key,
                extra = v.cid.takeIf { it > 0L }?.toString(),
            )
        }

    override suspend fun resolve(track: MusicTrack): String? = resolveStream(track)?.url

    override suspend fun resolveStream(track: MusicTrack): ResolvedMusicStream? {
        val bvid = track.id.substringBefore('_').trim()
        if (!bvid.startsWith("BV")) return null
        BiliApi.warmup()
        val guestHeaders = BiliApi.guestHeaders()
        val cid = track.extra?.toLongOrNull()?.takeIf { it > 0L }
            ?: resolveCid(bvid, guestHeaders)
            ?: return null

        val qualityPref = RadMusicPrefs.preferredQualityLabel
        val preferLossless = qualityPref.contains("无损") || qualityPref.contains("自动")
        val preferLow = qualityPref.contains("128")

        // 先按访客头试一次 WBI DASH（最稳、避免登录态 playurl -351 风控），
        // 已登录且需要无损 FLAC 时也可先试登录态失败立刻降级。
        val headerChain = buildList {
            if (BiliSettings.isLoggedIn && preferLossless) add(BiliApi.apiHeaders())
            add(guestHeaders)
        }

        for (hdrs in headerChain) {
            val dashJson = fetchDashJson(bvid, cid, hdrs)
            if (dashJson != null) {
                val candidates = BiliMusicAudioSelector.parseDashCandidates(dashJson)
                val picked = BiliMusicAudioSelector.pickAudio(
                    candidates = candidates,
                    preferLossless = preferLossless,
                    preferStandardLow = preferLow,
                )
                if (picked != null) {
                    return ResolvedMusicStream(
                        url = picked.first,
                        headers = hdrs + ("Referer" to "https://www.bilibili.com/"),
                        qualityLabel = picked.second,
                    )
                }
            }
        }

        // DASH 缺失时回退 MP4 直链（fnval=0 音视频合一，ExoPlayer 可直接解出音轨）
        val durl = runCatching { BiliApi.resolveStream(bvid, cid) }.getOrNull() ?: return null
        return ResolvedMusicStream(
            url = durl.url,
            headers = durl.headers + ("Referer" to "https://www.bilibili.com/"),
            qualityLabel = "B站直连",
        )
    }

    private suspend fun resolveCid(bvid: String, headers: Map<String, String>): Long? = runCatching {
        val text = Http.getText("$base/x/player/pagelist?bvid=${enc(bvid)}", timeoutMs = 10_000, headers = headers)
        val arr = JSONObject(text).optJSONArray("data") ?: return@runCatching null
        arr.optJSONObject(0)?.optLong("cid")?.takeIf { it > 0L }
    }.getOrNull()

    private suspend fun fetchDashJson(bvid: String, cid: Long, headers: Map<String, String>): JSONObject? {
        val params = mapOf(
            "bvid" to bvid,
            "cid" to cid.toString(),
            "qn" to "64",
            "fnval" to "4048",
            "fnver" to "0",
            "fourk" to "1",
        )
        val wbiUrl = runCatching {
            BiliWbi.signedUrl("$base/x/player/wbi/playurl", params, headers = headers)
        }.getOrNull()
        val urls = listOfNotNull(
            wbiUrl,
            "$base/x/player/playurl?bvid=${enc(bvid)}&cid=$cid&qn=64&fnval=4048&fnver=0&fourk=1",
        )
        for (url in urls) {
            val root = runCatching { JSONObject(Http.getText(url, timeoutMs = 12_000, headers = headers)) }.getOrNull()
            if (root != null && root.optInt("code", -1) == 0) {
                val dash = root.optJSONObject("data")?.optJSONObject("dash")
                if (dash != null) return dash
            }
        }
        return null
    }

    override suspend fun lyric(track: MusicTrack): List<LyricLine> {
        val kw = cleanBiliTitle(track.title)
        if (kw.isBlank()) return emptyList()
        return runCatching {
            val netease = MusicSourceStore.neteaseSource()
            val results = netease.search(kw, 1)
            val expectedMs = track.durationMs?.takeIf { it > 0L }
            val match = if (expectedMs != null) {
                results.minByOrNull { cand ->
                    val d = cand.durationMs?.takeIf { it > 0L } ?: return@minByOrNull Long.MAX_VALUE
                    kotlin.math.abs(d - expectedMs)
                }?.takeIf { cand ->
                    val d = cand.durationMs ?: 0L
                    d <= 0L || kotlin.math.abs(d - expectedMs) <= 45_000L
                } ?: results.firstOrNull()
            } else {
                results.firstOrNull()
            } ?: return emptyList()
            netease.lyric(match)
        }.getOrElse { emptyList() }
    }
}

/**
 * 第三方音源返回的音频流轻验真器：
 * 拦截返回 200 HTML 报错页、JSON 错误体、403/404/521 死链及 30 秒短试听片段，
 * 避免把假链接交给 ExoPlayer 导致起播报错后一路跌落到 B 站兜底。
 */
internal object MusicStreamValidator {

    private val BAD_CONTENT_TYPES = listOf("text/html", "application/json", "text/plain", "application/xml")

    fun parseTotalBytes(headers: Map<String, String>): Long {
        val range = headers["content-range"].orEmpty()
        val m = Regex("/(\\d+)\\s*$").find(range)
        if (m != null) return m.groupValues[1].toLongOrNull() ?: 0L
        return headers["content-length"]?.trim()?.toLongOrNull() ?: 0L
    }

    fun isAcceptableProbe(
        code: Int,
        contentType: String,
        headers: Map<String, String>,
        expectedDurationMs: Long?,
    ): Boolean {
        // 部分 CDN 不支持 HEAD / Range 返回 405/501，不误杀直接交 ExoPlayer 尝试
        if (code == 405 || code == 501) return true
        if (code !in 200..299) return false
        val ct = contentType.lowercase()
        if (BAD_CONTENT_TYPES.any { ct.contains(it) }) return false
        val totalBytes = parseTotalBytes(headers)
        if (totalBytes > 0L) {
            if (totalBytes < 120_000L) return false
            if (expectedDurationMs != null && expectedDurationMs >= 90_000L && totalBytes < 700_000L) {
                // 正常 1.5 分钟以上歌曲 128k 至少 > 1.4MB；< 700KB 极大概率是 30 秒 VIP 试听片段或占位音频
                return false
            }
        }
        return true
    }

    fun probeSync(
        url: String,
        headers: Map<String, String>,
        expectedDurationMs: Long?,
    ): Boolean = runCatching {
        val head = Http.requestAnySync(
            url = url,
            method = "HEAD",
            headers = headers,
            timeoutMs = 2_800,
        )
        if (head.code == 405 || head.code == 501 || head.code == 403) {
            val rangeRes = Http.requestAnySync(
                url = url,
                method = "GET",
                headers = headers + ("Range" to "bytes=0-1023"),
                timeoutMs = 2_800,
            )
            return@runCatching isAcceptableProbe(rangeRes.code, rangeRes.contentType, rangeRes.headers, expectedDurationMs)
        }
        isAcceptableProbe(head.code, head.contentType, head.headers, expectedDurationMs)
    }.getOrDefault(false)
}

/**
 * 酷我原生曲库源（免登录直连搜歌 / 榜单 / 歌单 / 逐字歌词 + 官方 MP3 直连）。
 * 配合 [MusicStreamValidator] 自动拦截 180KB VIP 短试听，仅放行完整免费音频。
 */
class KuwoMusicSource(private val def: MusicSourceDef) : MusicSource {

    override val key: String = def.key
    override val label: String = def.name

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36",
        "Referer" to "http://www.kuwo.cn/",
    )

    override suspend fun test(): Result<String> = runCatching {
        val list = KuwoMusicEngine.searchSongs("周杰伦", page = 0, limit = 10, sourceKey = def.key)
        if (list.isEmpty()) error("酷我接口无返回")
        "连接正常，搜到 ${list.size} 首"
    }

    override suspend fun search(query: String, page: Int, type: String): List<MusicTrack> =
        KuwoMusicEngine.searchSongs(query, page = (page - 1).coerceAtLeast(0), limit = 30, sourceKey = def.key)

    override suspend fun collections(): List<MusicCollection> =
        KuwoMusicEngine.leaderboards().take(12).map {
            MusicCollection(id = it.id, title = it.name, cover = it.cover, desc = it.info, sourceKey = def.key)
        }

    override suspend fun tracks(collection: MusicCollection): List<MusicTrack> =
        KuwoMusicEngine.boardSongs(collection.id, sourceKey = def.key).songs

    override suspend fun cover(track: MusicTrack): String? = track.cover

    override suspend fun lyric(track: MusicTrack): List<LyricLine> {
        val songId = resolveKuwoSongId(track) ?: return emptyList()
        val kwLyrics = runCatching { KuwoMusicEngine.fetchLyrics(songId) }.getOrDefault(emptyList())
        if (kwLyrics.isNotEmpty()) return kwLyrics
        val kw = "${cleanBiliTitle(track.title)} ${track.artist.orEmpty()}".trim()
        if (kw.isBlank()) return emptyList()
        return runCatching {
            val ne = MusicSourceStore.neteaseSource()
            val match = ne.search(kw, 1).firstOrNull() ?: return emptyList()
            ne.lyric(match)
        }.getOrElse { emptyList() }
    }

    override suspend fun resolve(track: MusicTrack): String? = resolveStream(track)?.url

    override suspend fun resolveStream(track: MusicTrack): ResolvedMusicStream? {
        val songId = resolveKuwoSongId(track) ?: return null
        val pref = RadMusicPrefs.preferredQualityLabel
        val url = KuwoMusicEngine.directPlayUrl(songId, pref) ?: return null
        val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            MusicStreamValidator.probeSync(url, headers, track.durationMs)
        }
        if (!ok) return null
        return ResolvedMusicStream(
            url = url,
            headers = headers,
            qualityLabel = "酷我直连 320K",
        )
    }

    private suspend fun resolveKuwoSongId(track: MusicTrack): String? {
        if (KuwoMusicEngine.isKuwoId(track.id)) {
            return KuwoMusicEngine.extractSongId(track.id).takeIf { it.isNotBlank() }
        }
        val kw = "${cleanBiliTitle(track.title)} ${track.artist.orEmpty()}".trim()
        if (kw.isBlank()) return null
        val match = runCatching { KuwoMusicEngine.searchSongs(kw, page = 0, limit = 5) }
            .getOrDefault(emptyList())
            .firstOrNull() ?: return null
        return KuwoMusicEngine.extractSongId(match.id).takeIf { it.isNotBlank() }
    }
}

/**
 * 洛雪（LX-Music v2）JS 音源脚本适配源（Olbyine 双平台路由架构）：
 *
 * - 曲库目录 / 搜歌 / 榜单 / 歌词默认依托酷我原生全曲库（`kw:`），同时无缝兼容网易云数字曲目（`wy`）；
 * - 点播取流时按曲目平台自动路由 `kw` / `wy`（主平台无返回时自动跨平台映射尝试另一平台），
 *   彻底打破单一平台版权墙并杜绝私自回退 B 站视频。
 */
class LxScriptMusicSource(private val def: MusicSourceDef) : MusicSource {

    override val key: String = def.key
    override val label: String = def.name

    private val netease by lazy { MusicSourceStore.neteaseSource() }
    private val kuwo by lazy { MusicSourceStore.kuwoSource() }

    private fun bindKey(tracks: List<MusicTrack>): List<MusicTrack> =
        tracks.map { it.copy(sourceKey = def.key) }

    override suspend fun test(): Result<String> = runCatching {
        val sample = MusicTrack(
            id = "kw:228908",
            title = "晴天",
            artist = "周杰伦",
            album = "叶惠美",
            durationMs = 269_000L,
            sourceKey = def.key,
        )
        val stream = resolveStream(sample)
            ?: error("脚本未返回可用播放地址（可能后端节点失效或限流）")
        "可用，已解析直链（${stream.qualityLabel ?: "脚本直链"}）"
    }

    override suspend fun search(query: String, page: Int, type: String): List<MusicTrack> =
        bindKey(KuwoMusicEngine.searchSongs(query, page = (page - 1).coerceAtLeast(0), limit = 30, sourceKey = def.key))

    override suspend fun collections(): List<MusicCollection> =
        kuwo.collections().map { it.copy(sourceKey = def.key) }

    override suspend fun tracks(collection: MusicCollection): List<MusicTrack> =
        bindKey(KuwoMusicEngine.boardSongs(collection.id, sourceKey = def.key).songs)

    override suspend fun cover(track: MusicTrack): String? =
        track.cover ?: if (KuwoMusicEngine.isKuwoId(track.id)) null else netease.cover(track)

    override suspend fun lyric(track: MusicTrack): List<LyricLine> =
        if (KuwoMusicEngine.isKuwoId(track.id)) kuwo.lyric(track) else netease.lyric(track)

    override suspend fun resolve(track: MusicTrack): String? = resolveStream(track)?.url

    override suspend fun resolveStream(track: MusicTrack): ResolvedMusicStream? {
        val code = runCatching { LxScriptCatalog.loadCode(def) }.getOrNull() ?: return null
        val metaJson = JSONObject()
            .put("name", def.name)
            .put("description", def.upstream)
            .toString()
        val initObj = JsRuntime.lxInstall(def.key, code, metaJson).getOrNull() ?: return null

        val isKuwoTrack = KuwoMusicEngine.isKuwoId(track.id)
        val primaryPlatform = if (isKuwoTrack) "kw" else "wy"
        val primaryId = if (isKuwoTrack) KuwoMusicEngine.extractSongId(track.id) else track.id

        requestForPlatform(initObj, primaryPlatform, primaryId, track)?.let { return it }

        val altPlatform = if (primaryPlatform == "kw") "wy" else "kw"
        val sourcesObj = initObj.optJSONObject("sources")
        if (sourcesObj != null && declaredQualities(initObj, altPlatform).isEmpty()) return null

        val kwQuery = "${cleanBiliTitle(track.title)} ${track.artist.orEmpty()}".trim()
        if (kwQuery.isBlank()) return null
        val altId = if (altPlatform == "wy") {
            runCatching { netease.search(kwQuery, 1).firstOrNull()?.id }.getOrNull()
        } else {
            runCatching {
                KuwoMusicEngine.searchSongs(kwQuery, page = 0, limit = 5).firstOrNull()?.id
                    ?.let { KuwoMusicEngine.extractSongId(it) }
            }.getOrNull()
        }
        if (!altId.isNullOrBlank()) {
            requestForPlatform(initObj, altPlatform, altId, track)?.let { return it }
        }
        return null
    }

    private suspend fun requestForPlatform(
        initObj: JSONObject,
        platform: String,
        songId: String,
        track: MusicTrack,
    ): ResolvedMusicStream? {
        val declared = declaredQualities(initObj, platform)
        val sourcesObj = initObj.optJSONObject("sources")
        if (sourcesObj != null && declared.isEmpty()) return null

        val pref = RadMusicPrefs.preferredQualityLabel
        val preferredOrder = when {
            pref.contains("128") -> listOf("128k", "320k")
            pref.contains("无损") || pref.contains("FLAC", ignoreCase = true) -> listOf("flac", "320k", "128k")
            else -> listOf("320k", "flac", "128k")
        }
        val candidates = if (declared.isNotEmpty()) {
            preferredOrder.filter { it in declared }.ifEmpty { declared.take(2) }
        } else {
            preferredOrder
        }

        val durSec = ((track.durationMs ?: 0L) / 1000L).coerceAtLeast(0L)
        val interval = if (durSec > 0L) "%02d:%02d".format(durSec / 60L, durSec % 60L) else ""
        val singer = track.artist.orEmpty()
        val albumName = track.album.orEmpty()

        val triedCandidates = candidates.take(2)
        val startedMs = android.os.SystemClock.elapsedRealtime()
        for (q in triedCandidates) {
            val remaining = 8_500L - (android.os.SystemClock.elapsedRealtime() - startedMs)
            if (remaining < 1_500L) break
            val musicInfo = JSONObject()
                .put("id", songId)
                .put("songmid", songId)
                .put("rid", songId)
                .put("hash", songId)
                .put("name", track.title)
                .put("singer", singer)
                .put("albumName", albumName)
                .put("albumId", "")
                .put("source", platform)
                .put("interval", interval)
                .put("meta", JSONObject().put("songId", songId).put("albumName", albumName))
            val infoJson = JSONObject()
                .put("type", q)
                .put("musicInfo", musicInfo)
                .toString()

            val res = JsRuntime.lxRequest(def.key, platform, "musicUrl", infoJson, timeoutMs = remaining.coerceAtMost(5_500L))
            val url = res.getOrNull()
                ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            if (!url.isNullOrBlank()) {
                val streamHeaders = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36",
                )
                val valid = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    MusicStreamValidator.probeSync(url, streamHeaders, track.durationMs)
                }
                if (valid) {
                    return ResolvedMusicStream(
                        url = url,
                        headers = streamHeaders,
                        qualityLabel = "${def.name.take(6)} ${q.uppercase()}",
                    )
                }
            }
            val errMsg = res.exceptionOrNull()?.message.orEmpty()
            if (errMsg.contains("超时") || errMsg.contains("无法连接") || errMsg.contains("timeout", ignoreCase = true)) {
                break
            }
        }
        return null
    }

    private fun declaredQualities(initObj: JSONObject, platform: String = "kw"): List<String> {
        val target = initObj.optJSONObject("sources")?.optJSONObject(platform) ?: return emptyList()
        val arr = target.optJSONArray("qualitys") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optString(i).trim().takeIf { it.isNotBlank() }
        }
    }
}
