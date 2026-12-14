package com.aiotvlauncher.feature.library

import android.content.Context
import com.aiotvlauncher.data.db.LibraryStore
import com.aiotvlauncher.data.db.MediaKind
import com.aiotvlauncher.data.drama.DramaEpisodeQueue
import com.aiotvlauncher.data.drama.DramaHub
import com.aiotvlauncher.feature.player.PlaybackHub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 「我的」页点短剧卡片时，不进详情页、直接把播放器拉起来。
 *
 * 为什么不复用影视页的 `DetailScreen(autoPlay)`：
 * 详情页的自动播放是「拿标题去全网站源搜索」，而短剧收藏存的是 `drama:<series_id>`，
 * 采集站里根本没有这些短剧，搜索必然空转 —— 这正是之前卡在
 * 「正在搜索片源并准备播放…」的原因。短剧自己有确定的源和分集接口，
 * 直接 `detail → episodes → 队列首集取流` 即可，既快又能保留连播。
 *
 * 失败时返回带可读原因的 [Result]，由 UI 决定提示方式；不抛到组合层。
 */
object DirectPlay {

    suspend fun playDrama(
        context: Context,
        seriesId: String,
        title: String,
        cover: String?,
        desc: String?,
        overrideEpIndex: Int? = null,
        overrideResumeMs: Long? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val app = context.applicationContext
            // 官网目录 / 云端收藏里的 series_id 是纯数字，详情与取流固定走内置红果源，
            // 不受用户当前选中的站源影响（与 DramaScreen.openDetail 的口径一致）。
            val src = (if (seriesId.isNotBlank() && seriesId.all { it.isDigit() }) {
                DramaHub.hongguo()
            } else null) ?: DramaHub.source()
                ?: error("短剧站源不可用，请到「设置 → 片源接入」检查")

            val d = src.detail(seriesId)
            val eps = src.episodes(seriesId)
            if (eps.isEmpty()) error("「${d.title}」没有可播放的分集")

            // 有进度就接着上次那一集，没有就第 1 集（兼容红果独立进度传入）
            val history = LibraryStore.progress("drama:$seriesId")
            val startEp = (overrideEpIndex ?: history?.episodeIndex ?: 0).coerceIn(0, eps.lastIndex)
            val resumeMs = when {
                overrideResumeMs != null -> overrideResumeMs.coerceAtLeast(0L)
                history != null && !history.finished && history.episodeIndex == startEp -> history.positionMs
                else -> 0L
            }

            val q = DramaEpisodeQueue(
                context = app,
                source = src,
                episodes = eps,
                seriesTitle = d.title,
            )
            val lines = q.load(startEp)
            if (lines.isEmpty() || lines.none { l -> l.episodes.any { it.url.startsWith("http") } }) {
                error("「${d.title}」第 ${startEp + 1} 集暂未取到播放地址，请稍后重试")
            }

            PlaybackHub.open(
                PlaybackHub.Request(
                    title = d.title.ifBlank { title },
                    overview = d.description ?: desc,
                    backdrop = d.cover ?: cover,
                    lines = lines,
                    lineIndex = 0,
                    episodeIndex = 0,
                    libraryId = "drama:$seriesId",
                    kind = MediaKind.DRAMA,
                    resumeFromMs = resumeMs,
                    queue = q,
                    startEpisodeIndex = startEp,
                    headers = q.lastHeaders,
                )
            )
        }
    }
}
