package eu.kanade.tachiyomi.animesource

import android.content.SharedPreferences
import com.aiotvlauncher.data.ext.ExtensionRuntimeContext
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode

/**
 * Aniyomi 的源接口。
 *
 * 扩展（`.apk` 里的 dex）会 `: AnimeHttpSource(), ConfigurableAnimeSource` 这样继承，
 * 所以我们提供的这两个接口/基类的成员签名必须和 Aniyomi 16.x 一致。
 * 上游这些方法都是 **suspend**，字节码里多一个 Continuation 参数。
 */
interface AnimeSource {

    /** 稳定的源 id（扩展里通常写成 `override val id = 1234L`）。 */
    val id: Long

    val name: String

    val lang: String

    val baseUrl: String

    /**
     * 源版本号。上游用它算源的稳定 id（`id = generateId(name, lang, versionId)`），
     * 扩展会调用 `getVersionId()` —— 没有这个方法就是 NoSuchMethodError。
     */
    val versionId: Int get() = 1

    suspend fun getAnimeDetails(anime: SAnime): SAnime

    suspend fun getEpisodeList(anime: SAnime): List<SEpisode>
}

interface AnimeCatalogueSource : AnimeSource {

    suspend fun getPopularAnime(page: Int): AnimesPage

    suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage

    suspend fun getLatestUpdates(page: Int): AnimesPage

    /**
     * 新 ABI 的统一列表入口（Aniyomi 1.x）。
     *
     * 有些扩展（movy 就是）**只**实现这一个，不再实现上面三个旧方法；
     * 宿主如果只调 getPopularAnime，会落进基类的默认实现并抛「没有实现 popularAnimeParse」，
     * 表现为「列表请求失败」。
     *
     * 这里给一个把旧方法桥接过来的默认实现：
     * - Popular / Latest 直接转旧方法 —— 老扩展什么都不用改；
     * - Search 需要 query/filters，签名对不上，故意抛 UnsupportedOperationException，
     *   让调用方回落到 getSearchAnime（宿主侧已按这个顺序兜底）。
     */
    suspend fun getAnimeList(
        fetchType: FetchType,
        page: Int,
    ): AnimesPage = when (fetchType) {
        FetchType.Popular -> getPopularAnime(page)
        FetchType.Latest -> getLatestUpdates(page)
        else -> throw UnsupportedOperationException(
            "${javaClass.simpleName} 不支持 getAnimeList($fetchType)，请用对应的旧入口",
        )
    }
}

/**
 * 可在设置里配置的源（登录、画质…）。
 *
 * 注意 [sourcePreferences] 必须有**默认实现**：扩展里会显式调用
 * `ConfigurableAnimeSource$DefaultImpls.getSourcePreferences(this)`，
 * 所以编译时必须生成 `$DefaultImpls`（见 build.gradle.kts 的
 * `-Xjvm-default=all-compatibility`）。
 */
interface ConfigurableAnimeSource {

    val sourcePreferences: SharedPreferences
        get() {
            val ctx = ExtensionRuntimeContext.context
                ?: throw IllegalStateException("扩展运行时未初始化")
            val suffix = (this as? AnimeSource)?.id?.toString() ?: javaClass.simpleName
            return ctx.getSharedPreferences("source_$suffix", android.content.Context.MODE_PRIVATE)
        }
}

/** 不计流量的源（上游用来省流量提示），空接口即可。 */
interface UnmeteredSource

/** 扩展的插件入口：`class XxxPlugin : AnimeSourceFactory { override fun createSources() = listOf(...) }` */
interface AnimeSourceFactory {
    fun createSources(): List<AnimeSource>
}
