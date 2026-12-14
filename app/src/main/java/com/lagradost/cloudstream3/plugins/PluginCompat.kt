package com.lagradost.cloudstream3.plugins

import android.content.Context
import android.content.res.Resources
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import java.io.File

/**
 * 插件模型。
 *
 * 注意 `Plugin` 和 `BasePlugin` 是**两个不同的类**：
 * 前者是官方 .cs3 的入口（`class XxxPlugin : Plugin()`），后者是 recloudstream 那套。
 * 少任何一个，对应生态的扩展都会在类加载阶段 `NoClassDefFoundError`。
 */
open class Plugin {
    open var resources: Resources? = null
    open var name: String = ""
    open var version: Int = 1

    open fun load(context: Context? = null) = Unit
    open fun beforeUnload() = Unit
}

open class SitePlugin {
    open var internalName: String = ""
    open var url: String = ""
    open var name: String = ""
}

/**
 * 字段是 5 个：`copy$default` 的描述符里 String/String/boolean/String/int 五个参数，
 * 少一个（比如把 version 写成 computed 属性）整条链就错位。
 */
data class PluginData(
    val internalName: String = "",
    val url: String = "",
    val isOnline: Boolean = false,
    val filePath: String? = null,
    val version: Int = 1,
) {
    val name: String get() = internalName
}

class PluginWrapper(
    val plugin: SitePlugin? = null,
    val repositoryData: RepositoryData? = null,
    val filePath: String? = null,
)

object PluginManager {
    private val loaded = LinkedHashMap<String, PluginWrapper>()

    fun getPlugins(): Map<String, PluginWrapper> = loaded

    fun getPluginsOnline(): Array<PluginData> = emptyArray()

    fun getPluginPath(context: Context?, internalName: String?, fileName: String?): File {
        val dir = File(context?.filesDir ?: File("."), "plugins")
        dir.mkdirs()
        return File(dir, fileName ?: "$internalName.cs3")
    }

    suspend fun loadSinglePlugin(context: Context?, path: String): String? = null

    fun unloadPlugin(internalName: String) {
        loaded.remove(internalName)
    }
}

object RepositoryManager {
    private var repos: Array<RepositoryData> = emptyArray()

    fun getRepositories(): Array<RepositoryData> = repos

    fun setRepositories(list: Array<RepositoryData>) {
        repos = list
    }

    suspend fun getRepoPlugins(repositoryData: RepositoryData?): Array<PluginData> = emptyArray()
}
