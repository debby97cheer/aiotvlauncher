package com.aiotvlauncher.data.ext

enum class RepoKind(val label: String) {
    CLOUDSTREAM("CloudStream"),
    ANIYOMI("Aniyomi/Mihon"),
    MIYON_PB("Mihon(pb)"),
    ZANGETSU("Zangetsu JS"),
}

data class BuiltinExtRepo(
    val id: String,
    val name: String,
    val url: String,
    val kind: RepoKind,
    val installable: Boolean = true,
    val note: String = "",
)

/** 开源空壳版不内置任何第三方或 NSFW 扩展仓库，由用户自行填写仓库地址或导入扩展包。 */
object BuiltinExtRepos {

    val ALL: List<BuiltinExtRepo> = emptyList()

    fun byId(id: String): BuiltinExtRepo? = null
}

data class RepoStatus(
    val ok: Boolean,
    val count: Int,
    val ms: Long,
    val message: String,
    val via: String,
    val at: Long = System.currentTimeMillis(),
)
