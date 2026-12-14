package com.aiotvlauncher.data.drama

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.tvbox.CmsApi
import com.aiotvlauncher.feature.player.EpisodeQueue

/**
 * 短剧的连播队列：播放器要第 N 集时，这里负责「解析 → 挑选清晰度 → 必要时解密」。
 *
 * ## 为什么在数据层实现，而不是播放器里
 * 播放器不认识短剧：它只知道「给我第 N 集的线路」。
 * 解析要调 `DramaSource`、解密要调 `DramaLocalDecoder`，两者都在数据层。
 * 把这段放在播放器里会把 `feature/player` 和 `data/drama` 绑死——
 * 以后接「影视剧连播」还得再写一遍。
 *
 * ## 清晰度策略
 * 短剧每集都要单独解析、加密的还要整集下载解密，**不可能把所有清晰度都解一遍**
 * （一集 3 档 × 1000 集 = 3000 次下载）。
 * 所以：记住用户首次选的那一档，之后每集都按它来；
 * 那一档拿不到时才回落到「最高的可用档」。
 */
class DramaEpisodeQueue(
    private val context: Context,
    private val source: DramaSource,
    /** 全部分集，按播放顺序。 */
    val episodes: List<DramaEpisode>,
    val seriesTitle: String,
    /**
     * 用户选定的清晰度标签（如 "720p"）。切集时优先保持同一档，
     * 拿不到再回落，避免「第 5 集突然变成 480p」。
     */
    private val preferredQuality: String? = null,
    /**
     * 解密进度回调（0f–1f + 说明）。只在首集加载时用得上：
     * 预加载是后台的，不需要给用户看进度条。
     */
    private val onDecodeProgress: ((Float, String) -> Unit)? = null,
) : EpisodeQueue {

    /**
     * 当前选定的清晰度标签。播放器里切清晰度时改它，下一集就按新的走。
     *
     * 用 @Volatile 是因为它会被 UI 线程写、解密协程读。
     */
    @Volatile
    private var currentQuality: String? = preferredQuality

    override val count: Int get() = episodes.size

    override fun titleOf(index: Int): String =
        episodes.getOrNull(index)?.title ?: "第 ${index + 1} 集"

    override fun playable(index: Int): Boolean =
        episodes.getOrNull(index)?.playable ?: false

    /** 记住最近一次解析出的档位，供播放器的清晰度浮层直接展示。 */
    private val qualityCache = java.util.concurrent.ConcurrentHashMap<Int, List<String>>()

    /** 这一档是不是 HEVC/H.265（codec 字段、档位名、地址里任一命中即算）。 */
    private fun isHevc(s: DramaStream) =
        s.codec?.contains("265", true) == true ||
            s.codec?.contains("hevc", true) == true ||
            s.quality.contains("HEVC", true) ||
            s.url.contains("hevc", true)

    override suspend fun qualities(index: Int): List<String> {
        qualityCache[index]?.let { return it }
        // 没解析过就先解析一遍（只取档位，不解密）
        val ep = episodes.getOrNull(index) ?: return emptyList()
        val list = runCatching { source.resolve(ep.id) }
            .getOrDefault(emptyList())
            .filter { it.playable }
            .map { it.quality }
            .distinct()
        if (list.isNotEmpty()) qualityCache[index] = list
        return list
    }

    override suspend fun defaultQuality(index: Int): String? = currentQuality

    override suspend fun load(index: Int, quality: String?): List<CmsApi.Line> {
        if (quality != null) currentQuality = quality
        return load(index)
    }

    override suspend fun load(index: Int): List<CmsApi.Line> {
        val ep = episodes.getOrNull(index)
            ?: throw DramaException("第 ${index + 1} 集不存在")

        // 已下载的优先本地：秒开、不耗流量、断网也能看。
        // 额外校验文件头是否为合法 MP4/TS/M3U8，防止不同短剧源短数字 ID（如 "12"）撞车旧损坏缓存导致 3003 无法解析。
        val seriesId = ep.seriesId.ifBlank { episodes.firstOrNull()?.seriesId.orEmpty() }
        if (seriesId.isNotBlank()) {
            DramaDownloader.localFile(context, seriesId, index)?.takeIf(::looksLikeValidMediaFile)?.let { f ->
                Log.i(TAG, "第 ${index + 1} 集命中本地下载")
                return listOf(
                    CmsApi.Line(
                        name = "已下载",
                        episodes = listOf(
                            CmsApi.Episode(
                                name = ep.title,
                                url = "file://" + f.absolutePath,
                            )
                        ),
                    )
                )
            }
        }

        val streams = runCatching { source.resolve(ep.id) }
            .getOrElse { e ->
                throw DramaException(
                    "取「${ep.title}」的播放地址失败：${e.message ?: e.javaClass.simpleName}",
                    retryable = true,
                    cause = e,
                )
            }
            .filter { it.playable }

        if (streams.isEmpty()) {
            throw DramaException("「${ep.title}」没有返回可用的播放地址", retryable = true)
        }

        qualityCache[index] = streams.map { it.quality }.distinct()

        // 优先用户选的那一档；没选/拿不到时，先在**非 HEVC**里挑码率最高的，
        // 再退到 HEVC 里最高的，最后兜第一个。
        //
        // 两个黄果源的 height/bitrate/codec 全是 0/null，旧写法 maxByOrNull 会退化成
        // 「永远取第一个」；而新源明确给了「高清(main)」与「HEVC」两档，华为/鸿蒙的
        // MediaCodec 创建 HEVC 解码器失败时 ExoPlayer 直接 DECODER_INIT_FAILED。
        // H.264 优先能覆盖所有支持 H.264 的设备，用户明确选了 HEVC 档时仍按选择走。
        val chosen = streams.firstOrNull { it.quality == currentQuality }
            ?: streams.filterNot(::isHevc).maxByOrNull { it.height * 1000L + it.bitrate / 1000 }
            ?: streams.filter(::isHevc).maxByOrNull { it.height * 1000L + it.bitrate / 1000 }
            ?: streams.first()

        val url = if (chosen.protected && !chosen.drmKeyHex.isNullOrBlank()) {
            /**
             * 加密集：**优先走在线解密代理**，不再整集下载。
             *
             * 旧实现是 `DramaLocalDecoder.decode()`：整集下完再解密，用户点一集要等几秒到十几秒，
             * 观感就是"先下载后播放"（用户明确反馈了这个问题）。
             *
             * 现在先试 [DramaStreamProxy]：只抓文件头拿索引，起本地 Range 代理，
             * 播放器边读边解。点开即播。
             *
             * 代理失败（CDN 不支持 Range / 找不到 moov / 索引解析不了）时
             * **回退到整集下载**——这条路虽然慢，但一定能播。宁可慢，不能黑屏。
             */
            val proxied = runCatching {
                DramaStreamProxy.prepare(
                    context = context,
                    sourceUrl = chosen.url,
                    keyHex = chosen.drmKeyHex!!,
                    headers = emptyMap(),
                )
            }.getOrNull()

            if (proxied != null) {
                Log.i(TAG, "第 ${index + 1} 集走在线解密代理：${proxied.url}")
                proxied.url
            } else {
                Log.w(TAG, "第 ${index + 1} 集在线代理不可用，回退整集下载解密")
                onDecodeProgress?.invoke(0f, "正在准备「${ep.title}」…")
                val result = DramaLocalDecoder.decode(
                    context = context,
                    url = chosen.url,
                    keyHex = chosen.drmKeyHex!!,
                    headers = emptyMap(),
                ) { p, msg -> onDecodeProgress?.invoke(p, msg) }
                "file://" + result.file.absolutePath
            }
        } else {
            chosen.url
        }

        Log.i(
            TAG,
            "第 ${index + 1} 集就绪：${chosen.quality} " +
                "${if (chosen.protected) "(已解密)" else "(明文)"}",
        )

        // 每条 line 只带 1 集：播放器的连播模式就是这么约定的。
        // 若源返回了多条明文备用线路（如爱看机器人 ikanbot 的多个资源站 CDN），一并作为备用 Line 交给播放器，
        // 这样首线报 403/404/444/超时 时，PlayerScreen 能自动故障切换到下一条可用线路！
        val lines = ArrayList<CmsApi.Line>()
        lines += CmsApi.Line(
            name = buildString {
                append(chosen.quality)
                if (chosen.height > 0) append(" · ${chosen.height}p")
                if (chosen.protected) append("（本地解密）")
            },
            episodes = listOf(CmsApi.Episode(name = ep.title, url = url)),
        )
        if (!chosen.protected && streams.size > 1) {
            val seenUrls = HashSet<String>().apply { add(url) }
            val seenHosts = HashSet<String>().apply {
                runCatching { java.net.URI(url).host?.lowercase() }.getOrNull()?.let(::add)
            }
            var backups = 0
            // 优先挑不同 CDN 主机的最多 3 条备用线路，避免同主机坏线（如 444）反复耗尽 2 分钟卡在准备页
            for (alt in streams) {
                if (alt === chosen || alt.protected) continue
                if (!seenUrls.add(alt.url)) continue
                val h = runCatching { java.net.URI(alt.url).host?.lowercase() }.getOrNull()
                if (h != null && !seenHosts.add(h)) continue
                lines += CmsApi.Line(
                    name = buildString {
                        append(alt.quality)
                        if (alt.height > 0) append(" · ${alt.height}p")
                    },
                    episodes = listOf(CmsApi.Episode(name = ep.title, url = alt.url)),
                )
                if (++backups >= 3) break
            }
        }
        return lines.also {
            // 取流时拿到的鉴权头（CloudFront 签名 Cookie 等）要交给播放器。
            // 播放器的 headers 是会话级的，这里按最近一次解析结果更新即可：
            // 同一个站点的 Cookie 在同一会话内是同一套。
            lastHeaders = chosen.headers
        }
    }

    /**
     * 最近一次取流需要的请求头。
     *
     * 黄果短剧这类站点的 `/play/{id}` 会下发 CloudFront 签名 Cookie，
     * m3u8 与切片不带它一律 403。播放器启动时把它塞进
     * `DefaultHttpDataSource.setDefaultRequestProperties`。
     */
    @Volatile
    var lastHeaders: Map<String, String> = emptyMap()
        private set

    /** 暴露给播放器的实时头：每次新建 DataSource 都会读它，换集后签名 Cookie 自动刷新。 */
    override val headers: Map<String, String> get() = lastHeaders

    override val supportsDanmaku: Boolean get() = source.supportsDanmaku

    override suspend fun danmakuOf(
        index: Int,
        durationMs: Long,
    ): List<com.aiotvlauncher.feature.player.DanmakuItem> {
        if (!source.supportsDanmaku) return emptyList()
        val ep = episodes.getOrNull(index) ?: return emptyList()
        val seriesId = ep.seriesId.ifBlank { episodes.firstOrNull()?.seriesId.orEmpty() }
        if (seriesId.isBlank() || ep.id.isBlank()) return emptyList()
        val effectiveDur = if (durationMs > 0L) durationMs else ep.durationMs
        return source.danmaku(seriesId, ep.id, effectiveDur)
    }

    /** 检查本地缓存文件是否以合法 MP4/TS/M3U8/FLV/MKV 魔数开头，避免损坏残片触发 3003 错误。 */
    private fun looksLikeValidMediaFile(file: java.io.File): Boolean {
        if (!file.isFile || file.length() < 64L) return false
        return runCatching {
            val head = ByteArray(16)
            val n = file.inputStream().use { it.read(head) }
            if (n < 8) return false
            val isMp4 = head[4] == 'f'.code.toByte() && head[5] == 't'.code.toByte() &&
                head[6] == 'y'.code.toByte() && head[7] == 'p'.code.toByte()
            val isTs = head[0] == 0x47.toByte()
            val isFlv = head[0] == 'F'.code.toByte() && head[1] == 'L'.code.toByte() && head[2] == 'V'.code.toByte()
            val isMkv = head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte()
            val isM3u8 = String(head, 0, minOf(n, 7), Charsets.US_ASCII).startsWith("#EXTM3U")
            isMp4 || isTs || isFlv || isMkv || isM3u8
        }.getOrDefault(false)
    }

    private companion object {
        const val TAG = "DramaQueue"
    }
}
