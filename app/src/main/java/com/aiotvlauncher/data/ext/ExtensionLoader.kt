package com.aiotvlauncher.data.ext

import android.content.Context
import com.aiotvlauncher.data.diag.LogFacade as Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.tvbox.Http
import dalvik.system.DexClassLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Modifier

/**
 * 扩展运行时：CloudStream / Aniyomi·Zangetsu / Mihon / LNReader 的通用加载器。
 *
 * 和 Spider 运行时共用同一套思路（下载 dex → DexClassLoader → 枚举类 → 按方法名
 * duck typing），差别在 **宿主 ABI**：这些生态的扩展是编译成 APK/dex 的类，
 * 方法参数/返回值用的是各自项目的宿主类型（SearchResponse、LoadResponse、
 * AnimesPage、SChapter…）。要把它们完整跑起来，得把对应项目的 api 模块打进本 App。
 *
 * 这一轮落地的是「加载器 + ABI 探测 + 反射适配骨架」：
 *  - 能实例化、且方法返回 JSON 字符串的扩展（如本仓库的 mock 扩展）可以直接浏览播放；
 *  - 引用了宿主类型的真实扩展会在实例化/调用时如实报出缺哪个类，
 *    不会静默假装成功，也不会让 App 崩。
 *
 * 协议层（SourceProvider）不用改，ABI 适配补齐后 UI 一行都不用动。
 */
object ExtensionLoader {

    private const val TAG = "ExtensionLoader"

    /**
     * 扩展 jar 的磁盘缓存有效期。
     *
     * 5.7.20 修复：`load(url, force)` 的 `force` 以前是**死参数**——函数体里从没读过它，
     * 于是 `ExtensionHub.loadAll` 传 `force = true` 的后果就是「每次冷启动都整包重下」。
     * N1 实测冷启动会因此多出一次几十 MB 的下载，且与首屏抢带宽。
     * 现在按 TTL 复用本地文件，只有超过 TTL 或显式 force（用户点「刷新」）才发请求。
     */
    private const val CACHE_TTL_MS = 12 * 60 * 60 * 1000L

    enum class Abi(val label: String, val markers: List<String>) {
        CLOUDSTREAM("CloudStream", listOf("getMainPage", "loadLinks", "load", "search")),
        // 老版叫 fetchPopularAnime/fetchSearchAnime，Aniyomi 16 起是 getPopularAnime/getSearchAnime
        ANIYOMI("Aniyomi", listOf("fetchPopularAnime", "getPopularAnime", "getVideoList", "fetchSearchAnime", "getSearchAnime")),
        MIHON("Mihon / Tachiyomi", listOf("fetchPopularManga", "getChapterList", "fetchSearchManga")),
        LNREADER("LNReader", listOf("parseNovel", "fetchNovels", "parseChapter")),
        UNKNOWN("未识别", emptyList()),
    }

    data class Handle(
        val className: String,
        val simpleName: String,
        val abi: Abi,
        val methods: List<String>,
        val instance: Any?,
        val note: String?,
        val meta: Map<String, String>,
        /** 对应落盘文件名（不含后缀），供设置页匹配已安装条目与卸载清理。 */
        val sourceKey: String = "",
    )

    var handles by mutableStateOf<List<Handle>>(emptyList())
        private set
    var status by mutableStateOf("未加载")
    var error by mutableStateOf<String?>(null)

    @Volatile private var app: Context? = null
    private val handlesLock = Any()

    private var bootLoaded = false

    fun init(context: Context) {
        app = context.applicationContext
        ExtensionRuntimeContext.attach(context)
        runCatching { com.lagradost.cloudstream3.CloudStreamApp.setContext(context.applicationContext) }
        // Injekt 注册表：扩展通过 Injekt.get<Application>() / get<SharedPreferences>() 取依赖
        runCatching {
            val scope = uy.kohesive.injekt.api.InjektScope.shared
            scope.register(android.app.Application::class.java, context.applicationContext as android.app.Application)
            scope.register(android.content.Context::class.java, context.applicationContext)
            scope.register(
                android.content.SharedPreferences::class.java,
                context.getSharedPreferences("extensions", Context.MODE_PRIVATE),
            )
            scope.register(okhttp3.OkHttpClient::class.java, eu.kanade.tachiyomi.network.NetworkHelper.client)
            // 新版扩展（keiyoushi 那批）普遍写 `private val json: Json = Injekt.get()`，
            // 只注册 Context/SharedPreferences 不够 —— 少了 Json 这个注册，看板能列出来，
            // 但一进播放线路解析就 NPE：
            // `Parameter specified as non-null is null: ... decodeFromBufferedSource`
            // （json 是 null，扩展拿它当扩展函数的接收者）。泥视频实测就是这一段。
            scope.register(
                kotlinx.serialization.json.Json::class.java,
                kotlinx.serialization.json.Json {
                    ignoreUnknownKeys = true
                    isLenient = true
                    coerceInputValues = true
                    explicitNulls = false
                    encodeDefaults = true
                    allowSpecialFloatingPointValues = true
                },
            )
            scope.register(
                eu.kanade.tachiyomi.network.NetworkHelper::class.java,
                eu.kanade.tachiyomi.network.NetworkHelper,
            )
        }
        // 装好的插件在进程重启后就没了（handles 是内存态）：启动时扫一遍目录重新加载。
        // 用独立 scope，不阻塞调用方（init 是从 UI 里调的）。
        if (bootLoaded) return
        bootLoaded = true
        bootScope.launch(Dispatchers.IO) {
            try {
                val dir = File(context.filesDir, "extensions")
                val files = dir.listFiles { f ->
                    f.extension == "cs3" || f.extension == "jar" || f.extension == "apk"
                }.orEmpty()
                for (f in files) loadFile(f, f.nameWithoutExtension)
            } finally {
                // 不管成功失败都要放行等待方，否则搜索会一直等到超时
                bootDone.complete(Unit)
            }
        }
    }

    /**
     * 启动扫描是否已经跑完。
     *
     * 冷启动后立刻搜索时，扩展还在逐个 DexClassLoader(13 个要十几秒)，
     * 这时 [ExtensionHub.providers] 拿到的是空列表 —— 用户看到的就是
     * 「扩展源 0 条（1 个源）」，再搜一次又好了。搜索侧先等一下这个信号。
     */
    private val bootDone = kotlinx.coroutines.CompletableDeferred<Unit>()

    suspend fun awaitReady(timeoutMs: Long = 15_000) {
        if (bootDone.isCompleted) return
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { bootDone.await() }
    }

    private val bootScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
    )

    fun appContext(): Context? = app
    val isLoaded: Boolean get() = handles.isNotEmpty()

    suspend fun load(url: String, force: Boolean = false): Result<Int> = withContext(Dispatchers.IO) {
        val ctx = app ?: return@withContext Result.failure(IllegalStateException("运行时未初始化"))
        val address = url.trim()
        if (address.isBlank()) return@withContext Result.failure(IllegalArgumentException("还没填扩展地址"))
        status = "下载中…"
        error = null
        runCatching {
            val dir = File(ctx.filesDir, "extensions").apply { mkdirs() }
            val file = File(dir, "runtime.jar")

            // 命中缓存就不再联网：冷启动省掉一次整包下载，失败时也还有旧 jar 可用。
            val cached = file.exists() && file.length() > 64
            val fresh = cached && !force && System.currentTimeMillis() - file.lastModified() < CACHE_TTL_MS
            if (!fresh) {
                val fetched = runCatching { Http.getBytes(address) }
                fetched.onSuccess { bytes ->
                    if (bytes.size < 64) error("扩展内容过小（${bytes.size} 字节）")
                    if (file.exists()) file.setWritable(true)
                    file.writeBytes(bytes)
                    file.setReadOnly()   // Android 10+ 的 W^X：dex 不能可写
                }.onFailure { e ->
                    // 有缓存就继续用旧的：网络抖动不该让整个扩展列表变空
                    if (!cached) throw e
                    Log.w(TAG, "扩展下载失败，改用本地缓存的旧 jar：${e.message}")
                }
            } else {
                Log.i(TAG, "扩展用本地缓存（${file.length() / 1024} KB），跳过下载")
            }

            val odex = File(dir, "odex").apply { mkdirs() }
            val loader = DexClassLoader(file.absolutePath, odex.absolutePath, null, ctx.classLoader)
            val names = classNames(file, dir)

            val found = ArrayList<Handle>()
            for (name in names) {
                if (name.startsWith("android.") || name.startsWith("java.") ||
                    name.startsWith("kotlin.") || name.startsWith("kotlinx.") ||
                    name.startsWith("com.aiotvlauncher.") || name.contains("$") ||
                    name.endsWith(".R") || name.endsWith(".BuildConfig")
                ) continue
                val clazz = runCatching { loader.loadClass(name) }.getOrNull() ?: continue
                if (clazz.isInterface || Modifier.isAbstract(clazz.modifiers)) continue
                val methods = runCatching { clazz.methods.map { it.name }.distinct() }.getOrDefault(emptyList())
                var abi = detect(methods)
                // 方法名可能被混淆/改签名，兜底再按接口判断一次（这是最可靠的特征）
                if (abi == Abi.UNKNOWN &&
                    runCatching {
                        eu.kanade.tachiyomi.animesource.AnimeSource::class.java.isAssignableFrom(clazz)
                    }.getOrDefault(false)
                ) {
                    abi = Abi.ANIYOMI
                }
                if (abi == Abi.UNKNOWN) continue
                val (instance, note) = instantiate(clazz)
                val meta = if (instance != null) readMeta(instance) else emptyMap()
                found += Handle(name, name.substringAfterLast('.'), abi, methods, instance, note, meta, sourceKey = "runtime")
            }
            if (found.isEmpty()) error("扩展里没找到 CloudStream / Aniyomi / Mihon / LNReader 风格的类")
            // 仅替换 runtime.jar 自身来源，绝不抹掉已安装的 .cs3 / .apk 插件
            synchronized(handlesLock) {
                val foundClasses = found.mapTo(HashSet()) { it.className }
                handles = handles.filterNot { it.sourceKey == "runtime" || it.className in foundClasses } + found
            }
            status = "已加载 ${handles.size} 个扩展（${found.joinToString { it.abi.label }.take(60)}）"
            Log.i(TAG, status)
            found.size
        }.onFailure {
            Log.w(TAG, "扩展加载失败", it)
            error = it.message ?: "加载失败"
            status = "加载失败"
        }
    }

    /**
     * 加载一个已经落盘的扩展文件（.cs3 / dex jar），并把结果**追加**到 handles。
     *
     * 与 [load] 的区别：load 是"换掉当前运行时"（老的调试入口），这个是插件仓库用的
     * ——装几个插件就有几个扩展，不能互相顶掉。
     */
    suspend fun loadFile(file: File, key: String): Result<Handle> = withContext(Dispatchers.IO) {
        val ctx = app ?: return@withContext Result.failure(IllegalStateException("运行时未初始化"))
        runCatching {
            if (!file.exists()) error("文件不存在：${file.name}")
            file.setReadOnly()   // Android 10+ W^X：dex 不能可写
            val odex = File(file.parentFile, "odex").apply { mkdirs() }
            val loader = DexClassLoader(file.absolutePath, odex.absolutePath, null, ctx.classLoader)
            val names = classNames(file, file.parentFile)

            val stemKey = file.nameWithoutExtension.ifBlank { key }
            val loaded = ArrayList<Handle>()
            var fallbackFailed: Handle? = null
            var lastNote: String? = null
            for (name in names) {
                if (name.startsWith("android.") || name.startsWith("java.") ||
                    name.startsWith("kotlin.") || name.startsWith("kotlinx.") ||
                    name.startsWith("com.aiotvlauncher.") || name.startsWith("com.lagradost.") ||
                    name.contains("$") || name.endsWith(".R") || name.endsWith(".BuildConfig")
                ) continue
                val clazz = runCatching { loader.loadClass(name) }.getOrNull() ?: continue
                if (clazz.isInterface || Modifier.isAbstract(clazz.modifiers)) continue

                // 1) Aniyomi 多源工厂：AnimeSourceFactory.createSources() 返回多个 AnimeSource
                val isFactory = runCatching {
                    eu.kanade.tachiyomi.animesource.AnimeSourceFactory::class.java.isAssignableFrom(clazz)
                }.getOrDefault(false)
                if (isFactory) {
                    val (factoryInst, note) = instantiate(clazz)
                    if (factoryInst is eu.kanade.tachiyomi.animesource.AnimeSourceFactory) {
                        val produced = runCatching { factoryInst.createSources() }.getOrDefault(emptyList())
                        for (src in produced) {
                            val srcMethods = runCatching { src.javaClass.methods.map { it.name }.distinct() }.getOrDefault(emptyList())
                            val meta = readMeta(src)
                            loaded += Handle(
                                className = "${src.javaClass.name}#${src.id}",
                                simpleName = meta["Name"]?.takeIf { it.isNotBlank() } ?: src.javaClass.simpleName,
                                abi = Abi.ANIYOMI,
                                methods = srcMethods,
                                instance = src,
                                note = null,
                                meta = meta,
                                sourceKey = stemKey,
                            )
                        }
                    } else if (fallbackFailed == null) {
                        lastNote = note
                    }
                    continue
                }

                val methods = runCatching { clazz.methods.map { it.name }.distinct() }.getOrDefault(emptyList())
                var abi = detect(methods)
                // 方法名可能被混淆/改签名，兜底再按接口/基类判断一次（这是最可靠的特征）
                if (abi == Abi.UNKNOWN &&
                    runCatching {
                        eu.kanade.tachiyomi.animesource.AnimeSource::class.java.isAssignableFrom(clazz)
                    }.getOrDefault(false)
                ) {
                    abi = Abi.ANIYOMI
                }
                if (abi == Abi.UNKNOWN &&
                    runCatching {
                        com.lagradost.cloudstream3.MainAPI::class.java.isAssignableFrom(clazz)
                    }.getOrDefault(false)
                ) {
                    abi = Abi.CLOUDSTREAM
                }
                if (abi == Abi.UNKNOWN) continue
                val (instance, note) = instantiate(clazz)
                val meta = if (instance != null) readMeta(instance) else emptyMap()
                val h = Handle(name, name.substringAfterLast('.'), abi, methods, instance, note, meta, sourceKey = stemKey)
                if (instance != null) {
                    loaded += h
                } else if (fallbackFailed == null) {
                    fallbackFailed = h
                    lastNote = note
                }
            }
            if (loaded.isEmpty()) {
                val failed = fallbackFailed ?: error("没找到可用的扩展类（$key）")
                error(failed.note ?: lastNote ?: "缺宿主类")
            }
            synchronized(handlesLock) {
                val newClasses = loaded.mapTo(HashSet()) { it.className }
                handles = handles.filterNot {
                    it.sourceKey.equals(stemKey, ignoreCase = true) || it.className in newClasses
                } + loaded
            }
            status = "已加载 ${handles.size} 个扩展"
            // 每加载一个扩展就打一次全量列表，7 个扩展能刷出 7 行几乎一样的日志，
            // 把导出缓冲挤掉一半。数量用 i（进缓冲），明细放 d（只在 logcat 里看）。
            Log.i(TAG, status)
            Log.d(TAG, "明细：" + handles.joinToString(", ") { "${it.simpleName}(${it.abi})" })
            loaded.first()
        }.onFailure {
            Log.w(TAG, "扩展 $key 加载失败", it)
            error = it.message ?: "加载失败"
        }
    }

    private fun detect(methods: List<String>): Abi {
        var best = Abi.UNKNOWN
        var bestScore = 0
        for (abi in Abi.entries) {
            if (abi == Abi.UNKNOWN) continue
            val score = abi.markers.count { it in methods }
            if (score > bestScore) {
                bestScore = score
                best = abi
            }
        }
        return best.takeIf { bestScore >= 2 } ?: Abi.UNKNOWN
    }

    private fun instantiate(clazz: Class<*>): Pair<Any?, String?> {
        // 依次尝试常见的构造形态：
        //  - 无参（多数 CloudStream 扩展、部分 Aniyomi 源）
        //  - (String)（Jellyfin 这类"服务器地址"源，先给空串，运行时会走设置）
        //  - (Context)
        val attempts: List<Pair<String, () -> Any>> = listOf(
            "无参" to { clazz.getDeclaredConstructor().apply { isAccessible = true }.newInstance() },
            "(String)" to {
                clazz.getDeclaredConstructor(String::class.java).apply { isAccessible = true }
                    .newInstance("")
            },
            "(Context)" to {
                val ctx = app ?: error("运行时未初始化")
                clazz.getDeclaredConstructor(android.content.Context::class.java)
                    .apply { isAccessible = true }.newInstance(ctx)
            },
        )
        var last: Throwable? = null
        var first: Throwable? = null
        for ((label, attempt) in attempts) {
            val r = runCatching(attempt)
            r.getOrNull()?.let { return it to null }
            val err = r.exceptionOrNull()
            // 「构造器不存在」只是"这个形态不适用"，真正的原因往往在第一次尝试里
            // （比如类初始化 <clinit> 引用了不存在的宿主符号）。所以两种分开记，
            // 报错时优先说第一次的真实异常，否则会误导成"缺 (String) 构造器"。
            if (first == null && unwrap(err) !is NoSuchMethodException) first = err
            last = err
            Log.w(TAG, "实例化 ${clazz.name}($label) 失败：${unwrap(err)}")
            // 注意：NoSuchMethodException 只是该形态构造器不存在，必须继续试 (String)/(Context)；
            // 只有 NoSuchMethodError / NoClassDefFoundError / ClassNotFoundException 才说明宿主缺符号，直接停。
            if (unwrap(last) is NoSuchMethodError || unwrap(last) is NoClassDefFoundError ||
                unwrap(last) is ClassNotFoundException
            ) break
        }
        // 真实扩展会引用宿主 API 类；缺依赖是预期内的，如实告诉用户缺哪个。
        // 只说 "NoSuchMethodException" 等于没说：用户既不知道缺哪个方法，也不知道
        // 是不是自己装错了版本。这里把类名/方法名/缺的类名一并给出。
        val root = unwrap(first ?: last)
        val detail = when (root) {
            is NoSuchMethodException -> "扩展要调用宿主里没有的方法 ${root.message ?: "（未知）"}"
            is NoClassDefFoundError -> "缺宿主类 ${root.message ?: "（未知）"}"
            is ClassNotFoundException -> "缺宿主类 ${root.message ?: "（未知）"}"
            is NoSuchMethodError -> "扩展要调用宿主里没有的方法 ${root.message ?: "（未知）"}"
            is NoSuchFieldError -> "扩展要读宿主里没有的字段 ${root.message ?: "（未知）"}"
            is IllegalAccessError -> "宿主符号可见性不对 ${root.message ?: "（未知）"}"
            is ExceptionInInitializerError -> "扩展静态初始化失败：${unwrap(root.cause)?.javaClass?.simpleName}"
            else -> root?.javaClass?.simpleName ?: "未知"
        }
        return null to "扩展无法实例化（$detail）"
    }

    /** 反射调用抛出的 InvocationTargetException 要拆开才看得到真正原因。 */
    private fun unwrap(t: Throwable?): Throwable? {
        var cur = t
        var guard = 0
        while (cur is java.lang.reflect.InvocationTargetException && cur.cause != null && guard++ < 5) {
            cur = cur.cause
        }
        return cur
    }

    /** 反射读扩展的展示信息：getName / name / baseUrl / lang… */
    private fun readMeta(instance: Any): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (getter in listOf("getName", "getBaseUrl", "getLang", "getVersionName", "getId")) {
            val value = runCatching {
                instance.javaClass.getMethod(getter).invoke(instance)?.toString()
            }.getOrNull()
            if (!value.isNullOrBlank()) out[getter.removePrefix("get")] = value
        }
        if (out.isEmpty()) {
            runCatching {
                val f = instance.javaClass.getDeclaredField("name").apply { isAccessible = true }
                f.get(instance)?.toString()?.let { out["Name"] = it }
            }
        }
        return out
    }

    /**
     * 列出扩展包里的类名。
     *
     * **不再走 `DexFile.loadDex`。** 那条路每次都会让 ART 真编一遍 dex
     * （复制到 `scan.dex` → dex2oat → 覆盖同一个文件 → 下次 checksum 又对不上），
     * 冷启动装了几个扩展就编几次，在 N1 这种 2GB 盒子上要白烧掉一两秒。
     * 现在直接读 dex 的 class_defs 表，内存里几十毫秒完事，详见 [DexIndex]。
     */
    private fun classNames(file: File, @Suppress("UNUSED_PARAMETER") dir: File): List<String> =
        DexIndex.classNames(file)

    /** 按方法名 duck typing 调用，参数只传基本类型，结果统一当 JSON 字符串处理。 */
    fun call(handle: Handle, names: List<String>, args: Array<Any?> = emptyArray()): String? {
        val instance = handle.instance ?: return null
        for (name in names) {
            val result = runCatching {
                val method = instance.javaClass.methods.firstOrNull { m ->
                    m.name == name && m.parameterTypes.size == args.size
                } ?: return@runCatching null
                method.isAccessible = true
                method.invoke(instance, *args)?.toString()
            }.getOrNull()
            if (!result.isNullOrBlank()) return result
        }
        return null
    }

    /** 卸载插件时从运行时里摘掉对应 handle。 */
    fun forget(key: String) {
        handles = handles.filterNot {
            it.sourceKey.equals(key, ignoreCase = true) ||
                it.className.contains(key, ignoreCase = true) ||
                it.simpleName.contains(key, ignoreCase = true)
        }
        status = if (handles.isEmpty()) "未加载" else "已加载 ${handles.size} 个扩展"
    }

    fun clear() {
        handles = emptyList()
        status = "未加载"
        error = null
    }

    fun describe(handle: Handle): String = buildList {
        add(handle.abi.label)
        handle.meta["Name"]?.let { add(it) }
        handle.meta["BaseUrl"]?.let { add(it) }
        handle.note?.let { add(it) }
    }.joinToString(" · ")
}
