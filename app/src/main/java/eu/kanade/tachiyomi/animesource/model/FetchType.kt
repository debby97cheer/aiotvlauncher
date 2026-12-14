package eu.kanade.tachiyomi.animesource.model

/**
 * 列表抓取类型（新 ABI）。
 *
 * Aniyomi 1.x 起，目录源的列表统一走 `getAnimeList(fetchType, page)`，
 * 由这一个参数区分「热门 / 最近更新 / 搜索 / 相关」。
 *
 * 为什么必须存在这个类：扩展在方法签名里引用它，类缺失时**整个源在类校验阶段**
 * 就抛 `ClassNotFoundException: eu.kanade.tachiyomi.animesource.model.FetchType`，
 * 界面只能显示「列表请求失败」，连 init 都进不去（movy 实测即此）。
 *
 * 取值顺序与上游一致，不要调整：旧扩展可能用序号存储/比较。
 */
enum class FetchType {
    Popular,
    Latest,
    Search,
    Related,
}
