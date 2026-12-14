package eu.kanade.tachiyomi.animesource.model

/**
 * 上游 Aniyomi 的 `SAnime.update_strategy` 枚举（宿主 ABI 补齐，5.7.19）。
 *
 * 新版扩展（实测 `Jable v14.3`）在 `animeDetailsParse` 里会写
 * `anime.update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE`，
 * 编译成 `invoke-interface SAnime.setUpdate_strategy(LAnimeUpdateStrategy;)V`。
 * 宿主模型里没有这个类型时，详情页解析直接抛
 * ```
 * NoClassDefFoundError: Didn't find class
 *   "eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy"
 * ```
 * 表现是「搜索能出 9 条，但点进去没有封面/选集」，与网络、站点、解析规则都无关。
 *
 * 宿主不做增量更新，这个值只用于让扩展字节码能跑通，不参与业务逻辑。
 */
enum class AnimeUpdateStrategy {
    ALWAYS_UPDATE,
    ONLY_FETCH_ONCE,
}
