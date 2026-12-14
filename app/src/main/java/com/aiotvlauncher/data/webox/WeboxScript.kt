package com.aiotvlauncher.data.webox

import java.io.File

/**
 * 一个 WeBox 脚本（`*.webox.js`）。
 *
 * ## 为什么扫描阶段只做正则、不执行脚本
 * 用户目录里可能躺着几十个脚本，其中还有语法错误或半截下载的。为了在「列表」里
 * 显示名字就把每个脚本都 eval 一遍，等于每次进设置页都跑几十次 JS：
 * 慢，而且任何一个死循环都会把界面拖住。
 *
 * `WeBox.define({ id:"...", name:"...", ... })` 的字面量足够用正则取到，
 * 真正的执行只发生在用户点「测试」或真正取数据的时候。
 * [error] 非空表示这个文件看起来不是 WeBox 脚本，列表里要标灰并给出原因。
 */
data class WeboxScript(
    val file: File,
    val id: String,
    val name: String,
    val version: String,
    val api: String,
    /** 声明了哪些入口：list / search / detail / play。 */
    val handlers: Set<String> = emptySet(),
    /** api 1.3+ 的 `category`：js / podcast / radio / live。决定进影视、音乐还是直播列表。 */
    val category: String = "js",
    /** 是否为直播类脚本（如央视频原生 / 电视直播），启用后自动汇入「直播」Tab。 */
    val isLive: Boolean = false,
    /** 是否来自已解密的 WBXJS1 (.webox.enc / .enc) 脚本容器。 */
    val encrypted: Boolean = false,
    val error: String? = null,
) {
    val ok: Boolean get() = error == null

    /** 展示用的一行摘要。 */
    val summary: String
        get() = when {
            error != null -> error
            else -> buildString {
                append("v").append(version.ifBlank { "?" })
                append(" · api ").append(api.ifBlank { "?" })
                if (encrypted) append(" · ENC")
                if (handlers.isNotEmpty()) append(" · ").append(handlers.joinToString("/"))
            }
        }

    companion object {

        /** 剥离超大内联 Base64 图标（常达 20–50KB），避免把 define 扫描窗口撑爆。 */
        private val DATA_URI_RE = Regex("""data:image/[^"'\s]+""")
        private val CONFIG_BLOCK_RE = Regex("""\b(?:const|let|var)\s+CONFIG\s*=\s*\{[\s\S]{0,4096}?\}""")
        private val META_FN_RE = Regex("""\bfunction\s+meta\s*\([^)]*\)\s*\{[\s\S]{0,1024}?\}""")

        private val ID = Regex("""(?:["']id["']|\bid)\s*:\s*["']([^"']+)["']""")
        private val NAME = Regex("""(?:["']name["']|\bname)\s*:\s*["']([^"']+)["']""")
        private val VERSION = Regex("""(?:["']version["']|\bversion)\s*:\s*["']([^"']+)["']""")
        private val API = Regex("""(?:["']api["']|\bapi)\s*:\s*["']([^"']+)["']""")
        private val CATEGORY = Regex("""(?:["']category["']|\bcategory)\s*:\s*["']([^"']+)["']""")
        private val HANDLER = Regex("""(?:\b(list|search|detail|play|filters)\s*(?:\(|:)|,\s*(list|search|detail|play|filters)\b(?=\s*[,}]))""")

        /** 从 define 块中的变量引用（如 `version: SOURCE_VERSION`）回溯脚本顶部的常量字面量。 */
        private fun resolveIdentProp(block: String, fullSource: String, prop: String): String {
            val ident = Regex("""\b$prop\s*:\s*([A-Za-z_${'$'}][\w${'$'}]*)\b""")
                .find(block)?.groupValues?.get(1) ?: return ""
            if (ident == "null" || ident == "undefined" || ident == "true" || ident == "false") return ""
            val decl = Regex("""\b(?:const|let|var)\s+${Regex.escape(ident)}\s*=\s*["']([^"']+)["']""")
            return decl.find(fullSource)?.groupValues?.get(1).orEmpty()
        }

        /** 从文件内容（明文或已由 [WeboxEncCodec] 解密的 JS 源码）里解析元数据；解析不出来就返回带 [error] 的对象。 */
        fun parse(file: File, source: String, encrypted: Boolean = false): WeboxScript {
            val trimmed = source.trimStart()
            // 未经解密的 WBXJS1 密文直接进来时，给出明确密钥提示
            if (trimmed.startsWith(WeboxEncCodec.PREFIX)) {
                val baseName = file.name
                    .removeSuffix(".webox.enc")
                    .removeSuffix(".enc")
                val keyId = WeboxEncCodec.peekKeyId(trimmed)
                return WeboxScript(
                    file = file,
                    id = "",
                    name = baseName.ifBlank { file.name },
                    version = "WBXJS1",
                    api = "enc",
                    encrypted = true,
                    error = "WBXJS1 加密脚本缺少解密密钥 ${WeboxEncCodec.KEYS_FILE_NAME}（需要 key_id=${keyId ?: "?"}）：请通过扫码上传或放入脚本目录后刷新",
                )
            }
            val clean = source.replace(DATA_URI_RE, "data:image/stripped")
            val marker = clean.lastIndexOf("WeBox.define")
            // WeBox 的判定就是源码里出现 `WeBox.define`
            if (marker < 0) {
                // 也接受老式 xptv 的 WidgetMetadata，但要明确标注不被本宿主支持
                return WeboxScript(
                    file = file, id = "", name = file.name, version = "", api = "",
                    error = if (clean.contains("WidgetMetadata")) {
                        "xptv/WidgetMetadata 格式，本宿主暂不支持"
                    } else {
                        "不是 WeBox 脚本（缺少 WeBox.define）"
                    },
                )
            }
            // 先在 WeBox.define 之后 16KB 窗口内提取（已剥离 Base64 大图标，不会再被 icon 截断）；
            // 若采用 `WeBox.define(meta({...}))` + 顶部 `const CONFIG = { "id": ..., "name": ... }` 写法，
            // 再依次回落到 CONFIG / meta() 块与常量引用（如 `version: SOURCE_VERSION`）。
            val body = clean.substring(marker, minOf(clean.length, marker + 16384))
            val configBlock = CONFIG_BLOCK_RE.find(clean)?.value.orEmpty()
            val metaBlock = META_FN_RE.find(clean)?.value.orEmpty()
            val cleanBaseName = file.name
                .removeSuffix(".webox.enc")
                .removeSuffix(".webox.js")
                .removeSuffix(".enc")
                .removeSuffix(".js")
                .ifBlank { file.name }

            val id = ID.find(body)?.groupValues?.get(1).orEmpty()
                .ifBlank { resolveIdentProp(body, clean, "id") }
                .ifBlank { ID.find(configBlock)?.groupValues?.get(1).orEmpty() }
                .ifBlank { ID.find(metaBlock)?.groupValues?.get(1).orEmpty() }
            val name = NAME.find(body)?.groupValues?.get(1).orEmpty()
                .ifBlank { resolveIdentProp(body, clean, "name") }
                .ifBlank { NAME.find(configBlock)?.groupValues?.get(1).orEmpty() }
                .ifBlank { NAME.find(metaBlock)?.groupValues?.get(1).orEmpty() }
                .ifBlank { cleanBaseName }
            val version = VERSION.find(body)?.groupValues?.get(1).orEmpty()
                .ifBlank { resolveIdentProp(body, clean, "version") }
                .ifBlank { VERSION.find(metaBlock)?.groupValues?.get(1).orEmpty() }
                .ifBlank { VERSION.find(configBlock)?.groupValues?.get(1).orEmpty() }
            val api = API.find(body)?.groupValues?.get(1).orEmpty()
                .ifBlank { resolveIdentProp(body, clean, "api") }
                .ifBlank { API.find(metaBlock)?.groupValues?.get(1).orEmpty() }
                .ifBlank { API.find(configBlock)?.groupValues?.get(1).orEmpty() }
            val handlers = HANDLER.findAll(body)
                .mapNotNull { m -> m.groupValues[1].ifBlank { m.groupValues[2] }.takeIf { it.isNotBlank() } }
                .toSet()

            val effectiveId = id.ifBlank {
                if (handlers.any { it in setOf("list", "search", "detail", "play") }) {
                    "dev.webox.file." + cleanBaseName.replace(Regex("[^0-9A-Za-z._\\u4e00-\\u9fa5-]"), "_")
                } else ""
            }
            if (effectiveId.isBlank()) {
                return WeboxScript(
                    file = file, id = "", name = name, version = "", api = "",
                    error = "define 里没有 id 字段",
                )
            }
            val category = CATEGORY.find(body)?.groupValues?.get(1)
                ?: CATEGORY.find(configBlock)?.groupValues?.get(1)
                ?: "js"
            val isLive = category.equals("live", ignoreCase = true) ||
                category.equals("tv", ignoreCase = true) ||
                clean.contains("kind:\"live\"") ||
                clean.contains("kind: \"live\"") ||
                clean.contains("kind:'live'") ||
                clean.contains("kind: 'live'") ||
                name.contains("央视频") ||
                name.contains("直播") ||
                effectiveId.contains("live", ignoreCase = true) ||
                effectiveId.contains("yangshipin", ignoreCase = true) ||
                effectiveId.contains("cctv", ignoreCase = true)
            return WeboxScript(
                file = file,
                id = effectiveId,
                name = name,
                version = version,
                api = api,
                handlers = handlers,
                category = category,
                isLive = isLive,
                encrypted = encrypted,
            )
        }
    }
}
