package com.lagradost.cloudstream3.syncproviders

import com.lagradost.cloudstream3.utils.UiText

/**
 * 同步（AniList / MAL / Trakt）相关的类型。
 *
 * 动漫类扩展几乎都会 `import ...syncproviders.*`，哪怕只用了一个 `SyncAPI.LibraryMetadata`。
 * 类不存在 → 扩展的整个 `SearchResponse` 构造链在类加载阶段就炸。
 *
 * 这里只保证**类型与签名**；真正的同步逻辑在宿主侧，扩展并不依赖它的实现。
 */

interface SyncAPI {
    data class LibraryList(
        val name: UiText?,
        val items: List<Any?> = emptyList(),
    )

    data class LibraryMetadata(
        val allLibraryLists: List<LibraryList> = emptyList(),
    )
}

class AuthUser(
    val name: String? = null,
    val id: Int? = null,
    val token: String? = null,
)

/**
 * 上游用 `SyncRepo(api).library()` 取同步库。返回值是 value class，Kotlin 会把方法名
 * mangle 成 `library-IoAF18A`。`@JvmName` 可以直接指定这个 JVM 名绕过源码标识符限制，
 * 于是扩展调 `SyncRepo.library-IoAF18A(Continuation)` 能链接上；我们没有同步账号体系，
 * 返回 null 让扩展走「无同步库」分支即可。
 */
class SyncRepo(private val api: SyncAPI) {
    fun authUser(): AuthUser? = null

    @Suppress("UNUSED")
    @JvmName("library-IoAF18A")
    suspend fun library(): Any? = null
}
