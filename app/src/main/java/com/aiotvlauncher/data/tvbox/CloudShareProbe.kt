package com.aiotvlauncher.data.tvbox

import com.aiotvlauncher.data.diag.LogFacade as Log
import com.aiotvlauncher.data.spider.SpiderLoader

/**
 * 网盘播放链路排障工具（只由 `--es cloudprobe <分享链接>` 触发）。
 *
 * TVBox 的标准链路是：站点 `categoryContent` 列文件 → `detailContent` 产出多段
 * `vod_play_url`（含 file_id）→ `playerContent(flag, 多段id, vipFlags)` 出直链。
 * 我们手上的「推送源」只给了裸分享链接，所以这里验证 spider 的浏览接口能否
 * 直接吃这个链接，从而把 file_id 补上。结果全部写 logcat 的 CloudShare。
 */
object CloudShareProbe {

    fun browse(url: String) {
        val shareId = Regex("""/s/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1) ?: url
        for (name in listOf("Pan", "PanQuark", "PanUC", "PanXunlei")) {
            val handle = SpiderLoader.handles.firstOrNull { it.simpleName == name } ?: continue
            val instance = handle.ensureInstance("")
            if (instance == null) {
                Log.i("CloudShare", "probe $name 实例化失败：${handle.lastError}")
                continue
            }
            for (tid in listOf(url, shareId)) {
                val raw = runCatching {
                    SpiderLoader.callString(
                        instance, "categoryContent",
                        listOf(
                            arrayOf<Any?>(tid, "1", false, HashMap<String, String>()),
                            arrayOf<Any?>(tid, "1", HashMap<String, String>()),
                        ),
                    )
                }.getOrNull()
                Log.i("CloudShare", "probe $name.categoryContent(${tid.take(60)}) -> ${raw?.take(700)}")
            }
            val detail = runCatching {
                SpiderLoader.callString(
                    instance, "detailContent",
                    listOf(arrayOf<Any?>(listOf(shareId)), arrayOf<Any?>(shareId)),
                )
            }.getOrNull()
            Log.i("CloudShare", "probe $name.detailContent($shareId) -> ${detail?.take(700)}")
        }
    }
}
