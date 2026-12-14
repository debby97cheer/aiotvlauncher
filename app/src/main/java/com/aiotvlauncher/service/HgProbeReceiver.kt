package com.aiotvlauncher.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.drama.hongguo.HgPlayback
import kotlinx.coroutines.runBlocking

/**
 * 红果取流诊断探针（排障用，不影响正常播放）。
 *
 * 红果取流失败时服务端只回「HTTP 200 + 0 字节」，界面上看不出是哪一层被拒。
 * 这个探针让整个验证流程不必依赖手动点播放：
 *
 * ```
 * adb shell am broadcast -a com.aiotvlauncher.HG_PROBE --es vid <分集id>
 * adb logcat -s DramaOHG
 * ```
 *
 * 它会在后台线程里跑一遍 [HgPlayback.resolve]，把每种签名组合（六头全真 /
 * 四头全真 / 六头占位）的 HTTP 结果逐条打进 `DramaOHG` 日志，据此判断
 * 服务端当前接受哪套口径。
 */
class HgProbeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val src = intent?.getStringExtra("src").orEmpty().trim()
        if (src.isNotBlank()) {
            probeSource(context.applicationContext, src)
            return
        }
        // B 站 DASH 高画质探针：--es bvid BVxxx --es qn 120（4K）
        val bvid = intent?.getStringExtra("bvid").orEmpty().trim()
        if (bvid.isNotBlank()) {
            val qn = intent?.getStringExtra("qn")?.toIntOrNull() ?: 120
            val play = intent?.getStringExtra("play") == "1"
            probeBiliDash(context.applicationContext, bvid, qn, play)
            return
        }
        val vid = intent?.getStringExtra("vid").orEmpty().trim()
        if (vid.isBlank()) {
            Log.w("DramaOHG", "探针：缺少 vid（adb shell am broadcast -a com.aiotvlauncher.HG_PROBE --es vid 123）")
            return
        }
        val app = context.applicationContext
        Thread({
            Log.w("DramaOHG", "探针开始：$vid")
            runCatching {
                val r = HgPlayback(app).resolve(vid)
                Log.w(
                    "DramaOHG",
                    "探针结果：streams=${r.streams.size} unauthorized=${r.unauthorized} " +
                        "rejected=${r.rejected}",
                )
                r.streams.take(4).forEach {
                    Log.w("DramaOHG", "  档位 ${it.quality} codec=${it.codec} hls=${it.hls} 加密=${it.protected}")
                }
            }.onFailure {
                Log.w("DramaOHG", "探针异常：${it.javaClass.simpleName} ${it.message}")
            }
        }, "hg-probe").start()
    }

    /**
     * 站源探针：跑「目录 → 详情 → 分集 → 取流」整条链，把每步结果打进日志。
     *
     * ```
     * adb shell am broadcast -n com.aiotvlauncher/.service.HgProbeReceiver \
     *     -a com.aiotvlauncher.SRC_PROBE --es src huangju
     * ```
     */
    private fun probeSource(app: Context, src: String) {
        Thread({
            val id = when (src.lowercase()) {
                "huangju", "黄剧" -> com.aiotvlauncher.data.drama.DramaHub.PRESET_HUANGJU
                "huangdou", "黄豆" -> com.aiotvlauncher.data.drama.DramaHub.PRESET_HUANGDOU
                "huangguo", "黄果" -> com.aiotvlauncher.data.drama.DramaHub.PRESET_HUANGGUO
                "edge", "黄果线路" -> com.aiotvlauncher.data.drama.DramaHub.PRESET_HUANGGUO_EDGE
                "languo", "蓝果" -> com.aiotvlauncher.data.drama.DramaHub.PRESET_LANGUO
                "huangguoai", "huangguo ai", "黄果ai" -> com.aiotvlauncher.data.drama.DramaHub.PRESET_HUANGUO_AI
                "huangguovideo", "huangguo-video", "黄果剧场" -> com.aiotvlauncher.data.drama.DramaHub.PRESET_HUANGUO_VIDEO
                "legacy", "huangguolegacy", "黄果旧版" -> com.aiotvlauncher.data.drama.DramaHub.PRESET_HUANGUO_LEGACY
                else -> ""
            }
            if (id.isBlank()) {
                Log.w(TAG, "站源探针：不认识的 src=$src")
                return@Thread
            }
            // 站源接口全是 suspend，这里在探针线程里开一个阻塞作用域即可
            runBlocking {
            runCatching {
                com.aiotvlauncher.data.drama.DramaHub.init(app)
                com.aiotvlauncher.data.drama.DramaHub.ensureDefaults(app)
                val entry = com.aiotvlauncher.data.drama.DramaHub.sources
                    .firstOrNull { it.id == id }
                    ?: run {
                        Log.w(TAG, "站源探针：列表里没有 $id（未解锁高级模式？）")
                        return@runCatching
                    }
                val source = com.aiotvlauncher.data.drama.DramaHub.sourceFor(entry)
                    ?: run {
                        Log.w(TAG, "站源探针：$id 被门控或未配置")
                        return@runCatching
                    }
                Log.w(TAG, "站源探针开始：$id (${entry.name})")

                val test = source.test()
                Log.w(TAG, "  test = ${test.isSuccess} ${test.exceptionOrNull()?.message ?: test.getOrNull()}")

                val channels = source.channels()
                Log.w(TAG, "  channels(${channels.size}) = ${channels.take(6).joinToString { it.name }}")

                val channel = channels.firstOrNull() ?: com.aiotvlauncher.data.drama.DramaChannel("list", "列表")
                val page = source.browse(channel, 1)
                Log.w(TAG, "  browse[${channel.name}] = ${page.items.size} 条 hasMore=${page.hasMore}")
                page.items.take(3).forEach { Log.w(TAG, "    · ${it.title} (id=${it.id})") }

                val first = page.items.firstOrNull()
                if (first == null) {
                    Log.w(TAG, "  目录为空，跳过详情/取流")
                    return@runCatching
                }
                val detail = source.detail(first.id)
                Log.w(TAG, "  detail = ${detail.title} 集数=${detail.episodeCount}")

                val eps = source.episodes(first.id)
                Log.w(TAG, "  episodes = ${eps.size} 集，可播 ${eps.count { it.playable }}")
                val ep = eps.firstOrNull()
                if (ep == null) {
                    Log.w(TAG, "  没有分集，跳过取流")
                    return@runCatching
                }
                val streams = source.resolve(ep.id)
                Log.w(TAG, "  resolve[${ep.title}] = ${streams.size} 档")
                streams.take(3).forEach { Log.w(TAG, "    → ${it.quality} hls=${it.hls} ${it.url.take(90)}") }
            }.onFailure { Log.w(TAG, "站源探针异常：${it.javaClass.simpleName} ${it.message}") }
            }
        }, "src-probe").start()
    }

    /**
     * B 站 DASH 高画质探针：直接调 resolveDash，打印选轨与生成的 MPD 内容。
     *
     * ```
     * adb shell am broadcast -n com.aiotvlauncher/.service.HgProbeReceiver \
     *     -a com.aiotvlauncher.BILI_PROBE --es bvid BVxxx --es qn 120
     * adb logcat -s DramaProbe
     * ```
     */
    private fun probeBiliDash(app: Context, bvid: String, qn: Int, play: Boolean = false) {
        Thread({
            Log.w("DramaProbe", "B站DASH探针开始 bvid=$bvid qn=$qn")
            runCatching {
                // 用详情接口拿 cid（取流必需）
                val detail = runBlocking {
                    com.aiotvlauncher.data.bili.BiliApi.detail(bvid)
                }
                val cid = detail.cid
                Log.w("DramaProbe", "  cid=$cid 登录=${com.aiotvlauncher.data.bili.BiliSettings.isLoggedIn}")
                val result = runBlocking {
                    com.aiotvlauncher.data.bili.BiliApi.resolveDash(
                        bvid, cid, qn, detail.video.durationSec * 1000L,
                    )
                }
                Log.w("DramaProbe", "  DASH 成功: quality=${result.quality} height=${result.videoHeight} " +
                    "audioOnly=${result.audioOnly} viaGuest=${result.viaGuest} mpd=${result.mpdPath}")
                val mpd = java.io.File(result.mpdPath)
                Log.w("DramaProbe", "  MPD 文件: exists=${mpd.exists()} size=${mpd.length()}B")
                val sanitized = mpd.readText().replace(Regex("(\\?[^<\"\\s]+)"), "?...")
                Log.w("DramaProbe", "  MPD 内容前600: " + sanitized.take(600).replace("\n", " "))
                if (play) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        com.aiotvlauncher.feature.player.PlaybackHub.open(
                            com.aiotvlauncher.feature.player.PlaybackHub.Request(
                                title = "DASH测试 ${result.quality}p",
                                overview = null,
                                backdrop = null,
                                lines = listOf(
                                    com.aiotvlauncher.data.tvbox.CmsApi.Line(
                                        "DASH", listOf(com.aiotvlauncher.data.tvbox.CmsApi.Episode("测试", ""))
                                    )
                                ),
                                lineIndex = 0, episodeIndex = 0,
                                headers = result.headers,
                                dashMpdPath = result.mpdPath,
                                libraryId = null,
                            )
                        )
                        Log.w("DramaProbe", "  已打开播放器播放 DASH")
                    }
                }
            }.onFailure { Log.w("DramaProbe", "B站DASH探针失败: ${it.javaClass.simpleName} ${it.message}") }
        }, "bili-dash-probe").start()
    }

    private companion object {
        const val TAG = "DramaProbe"
    }
}
