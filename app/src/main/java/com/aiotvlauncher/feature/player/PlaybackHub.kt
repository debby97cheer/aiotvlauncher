package com.aiotvlauncher.feature.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.providers.LiveChannel
import com.aiotvlauncher.data.providers.PlaybackReport
import com.aiotvlauncher.data.providers.ProviderSubtitle
import com.aiotvlauncher.data.tvbox.CmsApi

/**
 * 全屏播放请求。
 *
 * 放在 App 级别而不是影视页内部，是因为播放要盖住顶栏——播放是沉浸的，
 * 影视页那个内容区高度里塞不下一个正经播放器。
 *
 * 这里传的是「线路列表」而不是单个地址：同一条片子会有十几个采集线路，
 * 播放中随时可能因为某条线路卡住需要换线路，所以整份列表都带进播放器。
 */
object PlaybackHub {

    data class Request(
        val title: String,
        val overview: String?,
        val backdrop: String?,
        val lines: List<CmsApi.Line>,
        val lineIndex: Int,
        val episodeIndex: Int,
        /** 外挂字幕（Stremio subtitles 资源）；挂到 MediaItem 上，播放器「字幕」浮层里可切。 */
        val subtitles: List<ProviderSubtitle> = emptyList(),
        /** 取流需要的请求头（飞牛 token 等）。 */
        val headers: Map<String, String> = emptyMap(),
        /** 播放进度上报（飞牛 /play/record），null 表示不上报。 */
        val report: PlaybackReport? = null,
        /** 明确标记为「网页播放页」的地址：起播前先过 parses[] 解析服务。 */
        val parseTargets: Set<String> = emptySet(),
        /**
         * 本地进度记忆用的条目 id（`cms:<id>` / `stremio:<id>` …）。
         * 为空表示不记进度——直播这种就没有"看到一半"的概念。
         */
        val libraryId: String? = null,
        /** 内容种类，写进度时一起落库。 */
        val kind: MediaKind = MediaKind.VIDEO,
        /** 从进度接着播的位置（毫秒）。0 表示从头。 */
        val resumeFromMs: Long = 0,
        /**
         * CENC 内容密钥（hex）。非空时播放器建 ClearKey DRM 会话，
         * 用来解码红果这种 cenc-aes-ctr 加密的分集。null 表示普通明文流。
         */
        val drmKeyHex: String? = null,
        /**
         * 连播队列。非空表示「这是一部剧的第 N 集」，播放器会：
         * - 播完自动接下一集（默认开启，可在设置里关）
         * - 快播完时提前预加载下一集，切换时不黑屏
         *
         * 为空的场景：单集播放、直播、影视单集——这类没有"下一集"的概念。
         *
         * 为什么用队列而不是把全集塞进 `lines`：短剧每集都要单独解析+解密，
         * 一部剧上千集不可能开播前全解开。见 [EpisodeQueue] 的注释。
         */
        val queue: EpisodeQueue? = null,
        /** 起播时所在的集索引（queue 模式下有效）。 */
        val startEpisodeIndex: Int = 0,
        /**
         * 弹幕（按出现时间排序）。只有 B 站这类模块会带；
         * 为空时播放器不画叠加层，其它模块零影响。
         */
        val danmaku: List<DanmakuItem> = emptyList(),
        /** 弹幕显示参数（字号/透明度/密度/速度/显示区/彩色过滤），由 B 站 / A 站提供。 */
        val danmakuConfig: DanmakuConfig = DanmakuConfig(),
        /** 弹幕初始开关态（进入播放器后仍可在弹幕参数面板实时开关）。 */
        val danmakuEnabled: Boolean = true,
        /**
         * 直播频道列表（非空表示这是直播）。
         *
         * 播放器据此启用「左右方向键换台」：把当前频道换成上/下一个，
         * 线路列表随之整体替换。为空时左/右键仍是快退/快进，影视行为不变。
         */
        val live: List<LiveChannel> = emptyList(),
        /** 起播时在 [live] 里的下标。 */
        val liveIndex: Int = 0,
        /**
         * DASH MPD 清单的本地路径（B 站大会员高画质专用）。
         *
         * 非空时播放器用 DashMediaSource 打开这份 MPD（音视频分离），
         * 忽略 [lines] 里的 MP4 直链；为空时保持原有 Progressive/HLS 行为。
         * 分片请求的 Referer/Cookie 复用 [headers]。
         */
        val dashMpdPath: String? = null,
        /**
         * DASH 播放失败时的按需回退直链解析器（返回 url 与对应 headers）。
         * 当 B 站高画质走 DASH 且 lines 里未预先填普通 MP4 直链时，由播放器失败兜底触发。
         */
        val dashFallbackResolver: (suspend () -> Pair<String, Map<String, String>>?)? = null,
    )

    var request by mutableStateOf<Request?>(null)
        private set

    fun open(req: Request) {
        // 记住这次真正能播的线路：下次从「我的」页点同一条目可以直接起播，
        // 不必再拿标题去全网站源搜索（那条路径对短剧/冷门片经常搜不到，会卡在加载层）。
        // 只写内存快照 + 后台落盘，不阻塞起播，也不改 req 本身。
        runCatching { com.aiotvlauncher.data.db.PlayLinkCache.save(req) }
        request = req
    }

    fun close() {
        request = null
    }
}
