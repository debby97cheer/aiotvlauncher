package eu.kanade.tachiyomi.animesource.online

import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * Aniyomi 上游 `ParsedAnimeHttpSource` 基类兼容实现。
 *
 * 绝大多数基于 HTML 抓取的 Aniyomi 扩展都直接继承此类而非 `AnimeHttpSource`，
 * 此前宿主缺少该类，导致大量扩展加载瞬间即报 `NoClassDefFoundError`。
 */
abstract class ParsedAnimeHttpSource : AnimeHttpSource() {

    protected fun Response.asJsoup(html: String? = null): Document =
        Jsoup.parse(html ?: body?.string().orEmpty(), request.url.toString())

    // ── 热门 ──────────────────────────────────────────────────────────

    override fun popularAnimeParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animes = document.select(popularAnimeSelector()).map { element ->
            popularAnimeFromElement(element)
        }
        val hasNextPage = popularAnimeNextPageSelector()?.let { selector ->
            document.selectFirst(selector) != null
        } ?: false
        return AnimesPage(animes, hasNextPage)
    }

    protected abstract fun popularAnimeSelector(): String
    protected abstract fun popularAnimeFromElement(element: Element): SAnime
    protected abstract fun popularAnimeNextPageSelector(): String?

    // ── 搜索 ──────────────────────────────────────────────────────────

    override fun searchAnimeParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animes = document.select(searchAnimeSelector()).map { element ->
            searchAnimeFromElement(element)
        }
        val hasNextPage = searchAnimeNextPageSelector()?.let { selector ->
            document.selectFirst(selector) != null
        } ?: false
        return AnimesPage(animes, hasNextPage)
    }

    protected abstract fun searchAnimeSelector(): String
    protected abstract fun searchAnimeFromElement(element: Element): SAnime
    protected abstract fun searchAnimeNextPageSelector(): String?

    // ── 最近更新 ──────────────────────────────────────────────────────

    override fun latestUpdatesParse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animes = document.select(latestUpdatesSelector()).map { element ->
            latestUpdatesFromElement(element)
        }
        val hasNextPage = latestUpdatesNextPageSelector()?.let { selector ->
            document.selectFirst(selector) != null
        } ?: false
        return AnimesPage(animes, hasNextPage)
    }

    protected abstract fun latestUpdatesSelector(): String
    protected abstract fun latestUpdatesFromElement(element: Element): SAnime
    protected abstract fun latestUpdatesNextPageSelector(): String?

    // ── 详情 ──────────────────────────────────────────────────────────

    override fun animeDetailsParse(response: Response): SAnime =
        animeDetailsParse(response.asJsoup())

    protected abstract fun animeDetailsParse(document: Document): SAnime

    // ── 剧集 ──────────────────────────────────────────────────────────

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        return document.select(episodeListSelector()).map { episodeFromElement(it) }
    }

    protected abstract fun episodeListSelector(): String
    protected abstract fun episodeFromElement(element: Element): SEpisode

    // ── 视频线路 ──────────────────────────────────────────────────────

    override fun videoListParse(response: Response): List<Video> {
        val document = response.asJsoup()
        return document.select(videoListSelector()).map { videoFromElement(it) }
    }

    protected open fun videoListSelector(): String =
        throw UnsupportedOperationException("${javaClass.simpleName} 未实现 videoListSelector")

    protected open fun videoFromElement(element: Element): Video =
        throw UnsupportedOperationException("${javaClass.simpleName} 未实现 videoFromElement")

    protected open fun videoUrlParse(document: Document): String =
        throw UnsupportedOperationException("${javaClass.simpleName} 未实现 videoUrlParse")
}
