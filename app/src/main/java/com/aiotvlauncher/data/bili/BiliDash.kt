package com.aiotvlauncher.data.bili

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * DASH 轨道信息：对应 data.dash.video[] / audio[] 的一项。
 *
 * B 站返回的是标准 fMP4 + SegmentBase(sidx)：[initRange] 是初始化段字节区间
 * （如 "0-935"），[indexRange] 是 sidx 字节区间（如 "936-17703"）。
 */
data class BiliDashTrack(
    val id: Int,
    val baseUrl: String,
    val bandwidth: Int,
    val codecs: String,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val frameRate: String,
    val initRange: String,
    val indexRange: String,
    val backupUrls: List<String> = emptyList(),
)

/**
 * 取流结果。
 *
 * [mpdPath] 是本地生成的 MPD 绝对路径，播放器用 file:// 打开；
 * [headers] 必须与取流时一致（Referer/Cookie），否则 CDN 分片会 403；
 * [quality] 是实际选中的轨道 id（可能因档位不可用以至低于请求的 qn）。
 */
data class BiliDashResult(
    val mpdPath: String,
    val headers: Map<String, String>,
    val quality: Int,
    val viaGuest: Boolean,
    val videoHeight: Int,
    /** true = 未找到音频轨，MPD 中只有视频 AdaptationSet（无声音）。 */
    val audioOnly: Boolean = false,
)

/** 把 B 站 DASH JSON 转成播放器可直接打开的本地 MPD。 */
object BiliDash {

    /**
     * 按 [qn] 选轨并生成 MPD 文件。
     *
     * 视频：优先 id == qn（同 id 可能有多套编码，取码率最高的）；否则在 id <= qn
     * 的轨道里按 height/width/bandwidth 取最佳；若所有轨道都高于 qn，取 id 最小的兜底。
     * 音频：bandwidth 最高的一条。
     */
    fun selectAndBuildMpd(
        dashJson: JSONObject,
        qn: Int,
        cacheDir: File,
        durationMs: Long,
        cdnMode: BiliCdnMode = BiliSettings.cdnMode,
        preferredCodec: BiliVideoCodec = BiliSettings.videoCodec,
        preferredAudio: BiliAudioQuality = BiliSettings.audioQuality,
    ): BiliDashResult {
        val videos = parseTracks(dashJson.optJSONArray("video"), video = true)
            .filter { it.baseUrl.isNotBlank() }
        if (videos.isEmpty()) {
            throw IllegalStateException("该清晰度未提供 DASH 视频轨")
        }
        val rawVideo = selectVideo(videos, qn, preferredCodec)
        val video = rawVideo.copy(baseUrl = applyCdn(rawVideo.baseUrl, rawVideo.backupUrls, cdnMode))

        if (video.initRange.isBlank() || video.indexRange.isBlank()) {
            throw IllegalStateException("DASH 视频轨缺少 SegmentBase 分段信息")
        }

        val audios = parseTracks(dashJson.optJSONArray("audio"), video = false)
            .filter { it.baseUrl.isNotBlank() && it.initRange.isNotBlank() && it.indexRange.isNotBlank() }
        val rawAudio = audios.firstOrNull { it.id == preferredAudio.id } ?: audios.maxByOrNull { it.bandwidth }
        val audio = rawAudio?.copy(baseUrl = applyCdn(rawAudio.baseUrl, rawAudio.backupUrls, cdnMode))

        val dir = File(cacheDir, "bili_dash")
        if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
            error("无法创建 DASH 缓存目录：${dir.absolutePath}")
        }
        val resolvedDurationMs = when {
            durationMs > 0L -> durationMs
            dashJson.optLong("duration") > 0L -> dashJson.optLong("duration") * 1000L
            else -> 0L
        }
        // 文件名带时间戳 + qn，换集/重复调用不会互相覆盖；系统 cacheDir 会自行清理。
        val file = File(dir, "mpd_${System.currentTimeMillis()}_${qn}.mpd")
        file.writeText(buildMpd(resolvedDurationMs, video, audio), Charsets.UTF_8)

        return BiliDashResult(
            mpdPath = file.absolutePath,
            headers = emptyMap(), // 由 BiliApi.resolveDash 用同一次请求的 headers 覆盖
            quality = video.id,
            viaGuest = false,     // 同上，由调用方覆盖
            videoHeight = video.height,
            audioOnly = audio == null,
        )
    }

    private fun parseTracks(arr: JSONArray?, video: Boolean): List<BiliDashTrack> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val base = o.optString("baseUrl").ifBlank { o.optString("base_url") }
            if (base.isBlank()) return@mapNotNull null
            val seg = o.optJSONObject("segment_base") ?: o.optJSONObject("SegmentBase")
            val backupsArr = o.optJSONArray("backupUrl") ?: o.optJSONArray("backup_url")
            val backups = (0 until (backupsArr?.length() ?: 0)).mapNotNull { j ->
                backupsArr?.optString(j)?.takeIf { it.startsWith("http") }
            }
            BiliDashTrack(
                id = o.optInt("id"),
                baseUrl = base,
                bandwidth = o.optInt("bandwidth"),
                codecs = o.optString("codecs"),
                mimeType = o.optString("mimeType")
                    .ifBlank { if (video) "video/mp4" else "audio/mp4" },
                width = o.optInt("width"),
                height = o.optInt("height"),
                frameRate = o.optString("frameRate"),
                initRange = seg?.let { s ->
                    s.optString("initialization")
                        .ifBlank { s.optString("Initialization") }
                        .ifBlank { s.optString("initRange") }
                }.orEmpty(),
                indexRange = seg?.let { s ->
                    s.optString("index_range").ifBlank { s.optString("indexRange") }
                }.orEmpty(),
                backupUrls = backups,
            )
        }
    }

    /** 按 BiliSail CDN 策略改写或挑选非 PCDN 线路，避免冷门 PCDN 节点卡顿。 */
    fun applyCdn(
        baseUrl: String,
        backupUrls: List<String> = emptyList(),
        mode: BiliCdnMode = BiliSettings.cdnMode,
    ): String {
        val candidates = (listOf(baseUrl) + backupUrls).filter { it.isNotBlank() }
        if (mode == BiliCdnMode.AUTO) return baseUrl
        if (mode == BiliCdnMode.NO_PCDN) {
            return candidates.firstOrNull { !isPcdnUrl(it) } ?: baseUrl
        }
        val targetHost = mode.hostOverride ?: return baseUrl
        val picked = candidates.firstOrNull { !isPcdnUrl(it) } ?: baseUrl
        return rewriteHost(picked, targetHost)
    }

    private fun isPcdnUrl(url: String): Boolean {
        val lower = url.lowercase()
        return ".mcdn." in lower || "szbdyd.com" in lower || "pcdn" in lower
    }

    private fun rewriteHost(url: String, newHost: String): String {
        val idx = url.indexOf("://")
        if (idx < 0) return url
        val scheme = url.substring(0, idx)
        val rest = url.substring(idx + 3)
        val slash = rest.indexOf('/')
        val curHost = if (slash >= 0) rest.substring(0, slash) else rest
        if ("bilivideo.com" !in curHost.lowercase()) return url
        val path = if (slash >= 0) rest.substring(slash) else ""
        return "$scheme://$newHost$path"
    }

    private fun selectVideo(
        tracks: List<BiliDashTrack>,
        qn: Int,
        preferredCodec: BiliVideoCodec = BiliSettings.videoCodec,
    ): BiliDashTrack {
        val exact = tracks.filter { it.id == qn }
        if (exact.isNotEmpty()) return exact.best(preferredCodec)
        val notHigher = tracks.filter { it.id <= qn }
        if (notHigher.isNotEmpty()) return notHigher.best(preferredCodec)
        return tracks.sortedBy { it.id }.first()
    }

    private fun List<BiliDashTrack>.best(preferredCodec: BiliVideoCodec = BiliSettings.videoCodec): BiliDashTrack {
        val pref = preferredCodec.prefix
        return sortedWith(
            compareBy<BiliDashTrack> { it.height }
                .thenBy { if (it.codecs.startsWith(pref, ignoreCase = true)) 1 else 0 }
                .thenBy { it.width }
                .thenBy { it.bandwidth }
                .thenBy { it.id }
        ).last()
    }

    /** 毫秒 → ISO8601 时长，整秒用 "PT600S"，带小数用 "PT1.5S"。 */
    private fun isoDuration(durationMs: Long): String {
        val ms = durationMs.coerceAtLeast(0L)
        val whole = ms / 1000L
        val frac = ms % 1000L
        if (frac == 0L) return "PT${whole}S"
        val tail = frac.toString().padStart(3, '0').trimEnd('0')
        return "PT${whole}.${tail}S"
    }

    /** BaseURL / 属性值必须转义，含 & 的 CDN 链接不转义会导致 MPD 解析失败。 */
    private fun xml(s: String): String = buildString(s.length + 16) {
        for (c in s) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(c)
            }
        }
    }

    private fun buildMpd(durationMs: Long, video: BiliDashTrack, audio: BiliDashTrack?): String {
        val sb = StringBuilder(1024)
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\"")
        if (durationMs > 0L) {
            sb.append(" mediaPresentationDuration=\"").append(xml(isoDuration(durationMs))).append('"')
        }
        sb.append(" minBufferTime=\"PT1.5S\"")
        sb.append(" profiles=\"urn:mpeg:dash:profile:isoff-on-demand:2011\">\n")
        sb.append("  <Period>\n")

        sb.append("    <AdaptationSet mimeType=\"video/mp4\" segmentAlignment=\"true\" startWithSAP=\"1\">\n")
        sb.append("      <Representation id=\"v\" bandwidth=\"").append(video.bandwidth.coerceAtLeast(0))
        sb.append("\" codecs=\"").append(xml(video.codecs.ifBlank { "avc1.64001F" }))
        sb.append("\" width=\"").append(video.width.coerceAtLeast(0))
        sb.append("\" height=\"").append(video.height.coerceAtLeast(0))
        sb.append("\" frameRate=\"").append(xml(video.frameRate.ifBlank { "30" }))
        sb.append("\">\n")
        // BaseURL / SegmentBase 不换行不缩进，避免文本节点带空白导致 URL 拼接出错。
        sb.append("        <BaseURL>").append(xml(video.baseUrl)).append("</BaseURL>\n")
        sb.append("        <SegmentBase indexRange=\"").append(xml(video.indexRange)).append("\">")
        sb.append("<Initialization range=\"").append(xml(video.initRange)).append("\"/>")
        sb.append("</SegmentBase>\n")
        sb.append("      </Representation>\n")
        sb.append("    </AdaptationSet>\n")

        if (audio != null) {
            sb.append("    <AdaptationSet mimeType=\"audio/mp4\" segmentAlignment=\"true\" startWithSAP=\"1\">\n")
            sb.append("      <Representation id=\"a\" bandwidth=\"").append(audio.bandwidth.coerceAtLeast(0))
            sb.append("\" codecs=\"").append(xml(audio.codecs.ifBlank { "mp4a.40.2" })).append("\">\n")
            sb.append("        <BaseURL>").append(xml(audio.baseUrl)).append("</BaseURL>\n")
            sb.append("        <SegmentBase indexRange=\"").append(xml(audio.indexRange)).append("\">")
            sb.append("<Initialization range=\"").append(xml(audio.initRange)).append("\"/>")
            sb.append("</SegmentBase>\n")
            sb.append("      </Representation>\n")
            sb.append("    </AdaptationSet>\n")
        }

        sb.append("  </Period>\n")
        sb.append("</MPD>\n")
        return sb.toString()
    }
}
