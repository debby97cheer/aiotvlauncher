package com.aiotvlauncher.data.store

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit

/**
 * Open Shelf 商店国内镜像与代理线路管理。
 *
 * - 为国内网络提供多条实测可用 GitHub Release/Raw 镜像（gh-proxy.com / gh-proxy.org / ghproxy.net / hk.gh-proxy.com），
 *   下载失败、返回 HTML 拦截页或超时时自动切换下一个节点，最后兜底 GitHub 直连；
 * - 图标、横幅与原始目录 Json 使用 `gcore.jsdelivr.net/gh/...` 加速 `raw.githubusercontent.com`；
 * - 支持用户手选预设节点或填写自定义前缀 / `{url}` 模板，持久化到 SharedPreferences `nexttv_store`。
 */
object StoreMirrors {

    enum class MirrorPreset(
        val id: String,
        val label: String,
        val desc: String,
        val prefix: String,
    ) {
        AUTO("auto", "自动优选（国内镜像）", "按国内实测线路自动故障切换，最后兜底直连", ""),
        GH_PROXY_COM("gh_proxy_com", "gh-proxy.com", "国内直连快线路（推荐）", "https://gh-proxy.com/"),
        GH_PROXY_ORG("gh_proxy_org", "gh-proxy.org", "备用国内加速线路", "https://gh-proxy.org/"),
        GHPROXY_NET("ghproxy_net", "ghproxy.net", "稳定代理线路", "https://ghproxy.net/"),
        HK_GH_PROXY("hk_gh_proxy", "hk.gh-proxy.com", "香港加速节点", "https://hk.gh-proxy.com/"),
        DIRECT("direct", "GitHub 直连", "适合已配置代理或海外网络", ""),
        CUSTOM("custom", "自定义镜像", "自定义前缀或含 {url} 模板", ""),
    }

    data class MirrorCandidate(
        val label: String,
        val url: String,
    )

    private const val PREFS_NAME = "nexttv_store"
    private const val KEY_PRESET = "mirror_preset"
    private const val KEY_CUSTOM = "mirror_custom"

    var selected by mutableStateOf(MirrorPreset.AUTO)
        private set

    var customTemplate by mutableStateOf("")
        private set

    @Volatile
    private var initialized = false

    private val workingMirrors = listOf(
        MirrorPreset.GH_PROXY_COM,
        MirrorPreset.GH_PROXY_ORG,
        MirrorPreset.GHPROXY_NET,
        MirrorPreset.HK_GH_PROXY,
    )

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val prefs = prefs(context)
            val savedId = prefs.getString(KEY_PRESET, MirrorPreset.AUTO.id)
            selected = MirrorPreset.entries.firstOrNull { it.id == savedId } ?: MirrorPreset.AUTO
            customTemplate = prefs.getString(KEY_CUSTOM, "").orEmpty()
            initialized = true
        }
    }

    fun setPreset(context: Context, preset: MirrorPreset) {
        init(context)
        selected = preset
        prefs(context).edit { putString(KEY_PRESET, preset.id) }
    }

    fun setCustomTemplate(context: Context, template: String) {
        init(context)
        val trimmed = template.trim()
        customTemplate = trimmed
        selected = if (trimmed.isNotEmpty()) MirrorPreset.CUSTOM else MirrorPreset.AUTO
        prefs(context).edit {
            putString(KEY_CUSTOM, trimmed)
            putString(KEY_PRESET, selected.id)
        }
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 将目标 URL 按指定前缀或含 `{url}` 的模板改写为镜像地址。 */
    fun rewriteWithTemplate(rawUrl: String, template: String): String {
        val clean = template.trim()
        if (clean.isEmpty()) return rawUrl
        if (clean.contains("{url}")) {
            return clean.replace("{url}", rawUrl)
        }
        val base = if (clean.endsWith("/")) clean else "$clean/"
        return base + rawUrl
    }

    private fun isGitHubHost(url: String): Boolean {
        val lower = url.lowercase()
        return lower.startsWith("https://github.com/") ||
            lower.startsWith("http://github.com/") ||
            lower.startsWith("https://raw.githubusercontent.com/") ||
            lower.startsWith("https://objects.githubusercontent.com/") ||
            lower.startsWith("https://release-assets.githubusercontent.com/")
    }

    /**
     * 按当前或指定镜像策略构造下载候选链，遇到节点失效时自动顺序尝试后续节点。
     */
    fun downloadCandidates(
        rawUrl: String,
        preset: MirrorPreset = selected,
        custom: String = customTemplate,
    ): List<MirrorCandidate> {
        val target = rawUrl.trim()
        if (target.isEmpty()) return emptyList()
        if (!isGitHubHost(target)) {
            return listOf(MirrorCandidate("直连", target))
        }

        val ordered = mutableListOf<MirrorCandidate>()
        when (preset) {
            MirrorPreset.AUTO -> {
                workingMirrors.forEach { m ->
                    ordered += MirrorCandidate(m.label, rewriteWithTemplate(target, m.prefix))
                }
                ordered += MirrorCandidate("GitHub 直连", target)
            }
            MirrorPreset.GH_PROXY_COM,
            MirrorPreset.GH_PROXY_ORG,
            MirrorPreset.GHPROXY_NET,
            MirrorPreset.HK_GH_PROXY -> {
                ordered += MirrorCandidate(preset.label, rewriteWithTemplate(target, preset.prefix))
                workingMirrors.filter { it != preset }.forEach { m ->
                    ordered += MirrorCandidate(m.label, rewriteWithTemplate(target, m.prefix))
                }
                ordered += MirrorCandidate("GitHub 直连", target)
            }
            MirrorPreset.CUSTOM -> {
                if (custom.isNotBlank()) {
                    ordered += MirrorCandidate("自定义镜像", rewriteWithTemplate(target, custom))
                }
                ordered += MirrorCandidate(
                    MirrorPreset.GH_PROXY_COM.label,
                    rewriteWithTemplate(target, MirrorPreset.GH_PROXY_COM.prefix),
                )
                ordered += MirrorCandidate(
                    MirrorPreset.GH_PROXY_ORG.label,
                    rewriteWithTemplate(target, MirrorPreset.GH_PROXY_ORG.prefix),
                )
                ordered += MirrorCandidate("GitHub 直连", target)
            }
            MirrorPreset.DIRECT -> {
                ordered += MirrorCandidate("GitHub 直连", target)
                ordered += MirrorCandidate(
                    MirrorPreset.GH_PROXY_COM.label,
                    rewriteWithTemplate(target, MirrorPreset.GH_PROXY_COM.prefix),
                )
                ordered += MirrorCandidate(
                    MirrorPreset.GH_PROXY_ORG.label,
                    rewriteWithTemplate(target, MirrorPreset.GH_PROXY_ORG.prefix),
                )
            }
        }
        return ordered.distinctBy { it.url }
    }

    /**
     * 图标 / 横幅 / 截图国内加速改写：
     * - `raw.githubusercontent.com/{owner}/{repo}/{branch}/{path}` 改写为 `gcore.jsdelivr.net/gh/...`；
     * - 其他 GitHub 地址按当前镜像前缀改写；直连模式下原样返回。
     */
    fun imageUrl(
        rawUrl: String?,
        preset: MirrorPreset = selected,
        custom: String = customTemplate,
    ): String? {
        val raw = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (preset == MirrorPreset.DIRECT) return raw

        val rawPrefix = "https://raw.githubusercontent.com/"
        if (raw.startsWith(rawPrefix)) {
            val rest = raw.removePrefix(rawPrefix)
            val parts = rest.split("/", limit = 4)
            if (parts.size == 4 && parts[0].isNotBlank() && parts[1].isNotBlank() && parts[2].isNotBlank()) {
                return "https://gcore.jsdelivr.net/gh/${parts[0]}/${parts[1]}@${parts[2]}/${parts[3]}"
            }
        }

        if (isGitHubHost(raw)) {
            return when {
                preset == MirrorPreset.CUSTOM && custom.isNotBlank() -> rewriteWithTemplate(raw, custom)
                preset.prefix.isNotBlank() -> rewriteWithTemplate(raw, preset.prefix)
                else -> rewriteWithTemplate(raw, MirrorPreset.GH_PROXY_COM.prefix)
            }
        }
        return raw
    }

    /**
     * 目录在线更新候选 URL：
     * - 优先访问上游 `wingedpanther.github.io/openshelf/{fileName}`；
     * - 若为 `catalog.json`，追加 `gcore.jsdelivr.net` 与 GitHub Raw 国内代理兜底。
     */
    fun catalogUrls(
        fileName: String,
        preset: MirrorPreset = selected,
        custom: String = customTemplate,
    ): List<MirrorCandidate> {
        val list = mutableListOf<MirrorCandidate>()
        val ghPagesRaw = "https://raw.githubusercontent.com/wingedpanther/openshelf/gh-pages/$fileName"
        // 优先走 gh-pages 国内镜像 + 官方 Pages，确保国内网络也能 2 秒秒拉最新目录
        list += MirrorCandidate(
            label = "gh-proxy (gh-pages)",
            url = rewriteWithTemplate(ghPagesRaw, MirrorPreset.GH_PROXY_COM.prefix),
        )
        list += MirrorCandidate(
            label = "Open Shelf 官方站点",
            url = "https://wingedpanther.github.io/openshelf/$fileName",
        )
        list += MirrorCandidate(
            label = "jsDelivr (gh-pages)",
            url = "https://gcore.jsdelivr.net/gh/wingedpanther/openshelf@gh-pages/$fileName",
        )
        if (fileName == "catalog.json") {
            val rawGitHub = "https://raw.githubusercontent.com/wingedpanther/openshelf/main/app/src/main/assets/catalog.json"
            list += MirrorCandidate(
                label = "jsDelivr CDN",
                url = "https://gcore.jsdelivr.net/gh/wingedpanther/openshelf@main/app/src/main/assets/catalog.json",
            )
            if (preset == MirrorPreset.CUSTOM && custom.isNotBlank()) {
                list += MirrorCandidate("自定义镜像", rewriteWithTemplate(rawGitHub, custom))
            }
            list += MirrorCandidate(
                label = MirrorPreset.GH_PROXY_COM.label,
                url = rewriteWithTemplate(rawGitHub, MirrorPreset.GH_PROXY_COM.prefix),
            )
            list += MirrorCandidate(
                label = MirrorPreset.GH_PROXY_ORG.label,
                url = rewriteWithTemplate(rawGitHub, MirrorPreset.GH_PROXY_ORG.prefix),
            )
        }
        return list.distinctBy { it.url }
    }
}
