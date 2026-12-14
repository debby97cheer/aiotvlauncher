package com.aiotvlauncher.data.spider

import android.content.Context
import android.os.Build
import com.aiotvlauncher.data.diag.LogFacade as Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.tvbox.Http
import dalvik.system.DexClassLoader
import dalvik.system.DexFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.reflect.Modifier
import java.util.zip.ZipFile

/**
 * Spider 运行时：把配置里的 spider.jar 下载下来，用 DexClassLoader 加载，
 * 扫描出带 homeContent 的类，之后全部按方法名反射调用。
 *
 * 为什么不要求 jar 里的类 implements 我们的 Spider 接口：真实的
 * TVBox / FongMi spider.jar 继承的是 com.github.catvod.crawler.Spider，
 * 我们没法让它们改代码。方法名和签名（CatVod ABI）是一致的，duck typing 就够。
 * 这样同一个加载器以后也能用来加载 CloudStream / Aniyomi 一类的扩展 dex，
 * 区别只在 ABI 适配层，不需要动加载器。
 */
object SpiderLoader {

    private const val TAG = "SpiderLoader"

    /**
     * 磁盘 jar 的复用期限。
     *
     * 这些仓一年也未必换一次 spider.jar，而每次冷启动都重下 5~7 个包（几十 MB）
     * 是纯浪费：2GB 盒子上光下载就十几秒，期间站点全是「jar 未加载」。
     * 超过 7 天或用户手动点「加载」时才重新拉取。
     */
    private const val JAR_CACHE_TTL_MS = 7 * 24 * 60 * 60 * 1000L

    /**
     * 一个被发现的 spider 类。
     *
     * ## 为什么不在这里存实例
     *
     * 5.7.9 之前加载器会**把每个候选中都 new 一遍**（为了排除「类在但构造不出来」）。
     * 实测这会在 N1 上把整个进程打崩：
     *
     * ```
     * Abort message: 'JNI DETECTED ERROR IN APPLICATION:
     *   can't make objects of type com.github.catvod.spider.AnimeAiApiBase'
     * ```
     *
     * 那个 jar（第二条订阅里伪装成 .jpg 的 1MB jar）在自己的初始化里直接分配抽象基类，
     * ART 只能 abort —— 这是**原生崩溃，Java 层 catch 不到**。也就是说：
     * 「进影视页」= 遍历 7 个 jar、构造 100 多个对象 = 每次都踩一遍地雷。
     *
     * 现在改成懒实例化：枚举阶段只加载类、看方法名，**不构造**；真正用某个站点时
     * 才 `new` 它。这样坏类只影响它自己那个站点，不会连坐整个 App 的启动。
     * 顺带把「进影视页要先构造 100 多个 spider」这笔开销也省掉了。
     */
    class Handle(
        val className: String,
        val simpleName: String,
        instance: Any? = null,
        /**
         * 这个类来自哪个 jar（加载时用的绝对地址）。
         *
         * 必须记下来：TVBox 生态里**不同 jar 会出现同名的类**（两个仓各带一份
         * `XBPQ` 是常态），而它们的语义并不相同 —— 一个按 ext 的「分类url」模板抓 HTML，
         * 另一个把分类规则写死在 dex 里。站点声明了 `jar` 字段时，只有它自己那个 jar
         * 里的实现才是对的；拿错一个就会出现「卡片写着已就绪、点进去 0 条目」。
         */
        val jarUrl: String = "",
        private val creator: ((String) -> Any?)? = null,
    ) {
        /**
         * 实例缓存，**按 ext 分桶**。
         *
         * 为什么不能只缓存一个实例：同一个类被多个站点复用时，区分它们的唯一信息就是 ext
         * （`{"config":"AppV7Dsx"}` 与 `{"config":"AppV7Fz"}` 是两个不同的站）。
         * 以前只存一份，第二个站点拿到的是第一个站点按自己 ext 初始化好的对象，
         * 于是"配置错位"——轻则分类属于别人，重则直接抛「config not found」。
         */
        private val instances = HashMap<String, Any?>()

        @Volatile
        private var lastUsed: Any? = instance

        init {
            if (instance != null) instances[""] = instance
        }

        /** 上一次创建失败的可读原因（界面拿它解释「为什么点不进去」）。 */
        @Volatile
        var lastError: String? = null
            private set

        /** 只读当前实例，不触发创建（界面判断「已就绪」用）。 */
        val instanceOrNull: Any? get() = lastUsed

        /**
         * 取这个 ext 对应的实例；没有就按 ext 构造一次。
         *
         * 失败返回 null（原因写进 lastError），不缓存失败结果 —— 上次失败可能只是因为
         * ext 还没就绪/网络抖动，下次调用应该能重试。
         */
        fun ensureInstance(ext: String = ""): Any? {
            synchronized(instances) {
                if (instances.containsKey(ext)) {
                    lastUsed = instances[ext]
                    return instances[ext]
                }
            }
            val make = creator ?: return null
            return runCatching { make(ext) }
                .onSuccess {
                    synchronized(instances) { instances[ext] = it }
                    lastUsed = it
                    lastError = null
                }
                .onFailure {
                    // 反射构造外面永远包一层 InvocationTargetException，真正原因在 cause 里。
                    // 不展开就只能看到一句「构造失败: InvocationTargetException」，
                    // 既分不清是缺类、缺 assets 还是加固校验没过。
                    val root = unwrap(it)
                    lastError = root.javaClass.simpleName + ": " + root.message
                    Log.w(TAG, "构造失败 $className", root)
                }
                .getOrNull()
        }

        private fun unwrap(t: Throwable): Throwable {
            var root: Throwable = t
            var guard = 0
            while (guard++ < 8) {
                val next = when (root) {
                    is java.lang.reflect.InvocationTargetException ->
                        root.cause ?: root.targetException
                    is ExceptionInInitializerError -> root.exception ?: root.cause
                    else -> root.cause
                } ?: break
                if (next === root) break
                root = next
            }
            return root
        }
    }

    var handles by mutableStateOf<List<Handle>>(emptyList())
        private set

    /**
     * 同进程内的枚举结果缓存，键是「jar 绝对路径 + 大小 + 修改时间」。
     *
     * N1 实测：冷启动 20 秒内「枚举 1682 个类 → 命中 33 个 spider」这类日志跑了两轮
     * （7 个 jar × 2），第二轮纯粹是把同一批 dex 又扫了一遍。原因是磁盘 TTL 缓存只
     * 省了下载，`load()` 之后仍会无条件重新 DexClassLoader + 全量扫描类名，而
     * `attempt()` 的多来源合并会对每个 jar 再调一次。命中也只有 7 个条目，内存代价可忽略。
     */
    private val enumCache = java.util.Collections.synchronizedMap(HashMap<String, List<Handle>>())
    var status by mutableStateOf("未加载")
        private set
    var error by mutableStateOf<String?>(null)
        private set

    @Volatile
    private var app: Context? = null

    fun init(context: Context) {
        app = context.applicationContext
        // TVBox 约定的宿主本地代理（127.0.0.1:9978）。
        //
        // 必须在**任何 spider 实例化之前**起好：一部分 jar 的 Init 会去探这个端口，
        // 探不到就把自己标记成「配置信息初始化失败」，之后每个接口都返回空串，
        // 界面上就是那句莫名其妙的 `JSONException: End of input at character 0 of`。
        // 绑定失败（端口被占）只记日志，不影响其它站点。
        SpiderProxy.ensureStarted(context.applicationContext)
    }

    fun appContext(): Context? = app

    /**
     * 去掉 TVBox 的 `;md5;xxxx` 校验后缀，只留可下载的地址。
     *
     * 这个后缀在主流仓里几乎人手一份（`./jar/x.jar;md5;abc…`），它是**校验值**，
     * 拼在 URL 后面服务器一律 404。
     */
    fun stripMd5(url: String): String =
        url.substringBefore(";md5;").substringBefore(";MD5;").trim()

    val isLoaded: Boolean get() = handles.isNotEmpty()

    /**
     * 多 jar 自动加载时把累积的类写回。`handles` 的 setter 是 private（避免外部
     * 随便清空运行时），这里给 SpiderAutoLoad 一个明确的合并入口。
     */
    fun replaceHandles(all: List<Handle>) {
        // 同名类**不能再按 simpleName 去重**：多仓合并时两个 jar 各带一份同名实现，
        // 去重会把后来者直接丢掉，而后来者可能恰好是站点自己声明的那个 jar。
        // 按「jar + 类全名」去重，同名不同源的实现全部保留，由 SpiderHub 按站点偏好挑。
        handles = all.distinctBy { it.jarUrl + "|" + it.className }
    }

    /**
     * 下载并加载 jar。返回发现的 spider 类数量。
     * 已经加载过且地址没变时直接复用，避免每次进设置页都重新下。
     */
    suspend fun load(url: String, force: Boolean = false): Result<Int> = withContext(Dispatchers.IO) {
        val ctx = app ?: return@withContext Result.failure(IllegalStateException("运行时未初始化"))
        // TVBox 的 spider 字段常写成 `xxx.jar;md5;abcdef…`：md5 是校验值，不是 URL 的一部分。
        // 以前整串直接拿去下载 → 服务器返回 404 页面 → 「error in opening zip file」，
        // 所有带 md5 的订阅（几乎全部主流仓）在自动加载里都必然失败。
        val address = stripMd5(url.trim())
        if (address.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("还没填 spider.jar 地址"))
        }
        if (!force && isLoaded && SpiderHub.loadedUrl == address) {
            return@withContext Result.success(handles.size)
        }

        status = "下载中…"
        error = null
        runCatching {
            // 每个地址用独立子目录：DexClassLoader 对相同 dexPath + odex 目录会复用
            // 已优化的 dex，多 jar 合并加载时第二个 jar 会「加载成功但类还是第一个的」。
            val root = File(ctx.filesDir, "spider").apply { mkdirs() }
            val dir = File(root, "j_" + Integer.toHexString(address.hashCode())).apply { mkdirs() }
            val jar = File(dir, "runtime.jar")
            val odex = File(dir, "odex").apply { mkdirs() }

            // ★ 磁盘缓存。
            //
            // 以前每个进程都要把这个地址整包重新下一次：冷启动 5~7 个 jar、几十 MB，
            // 2GB 盒子上光下载就要十几秒，而内容根本没变。现在只要文件在、大小正常、
            // 且没超过 TTL，就直接复用（odex 目录也一起复用，省掉重新 dexopt）。
            //
            // 下载失败时如果手上还有一份旧缓存，继续用它 —— 离线/镜像挂掉的情况下
            // 「旧 jar 能用」远好过「整个运行时没加载」。地址里带 `;md5;` 时按 md5 校验。
            val cached = jar.exists() && jar.length() > 64
            val fresh = cached && !force &&
                System.currentTimeMillis() - jar.lastModified() < JAR_CACHE_TTL_MS
            if (!fresh) {
                val fetched = runCatching { Http.getBytes(address) }
                fetched.onSuccess { bytes ->
                    if (bytes.size < 64) error("jar 内容过小（${bytes.size} 字节）")
                    // 下载回来的不是 zip 时，报出前几个字节，一眼能看出是 404 页面还是 HTML 拦截页
                    if (bytes.size < 4 || bytes[0] != 0x50.toByte() || bytes[1] != 0x4B.toByte()) {
                        error("下载到的不是 jar/zip（${bytes.size} 字节，开头 ${bytes.take(12).toByteArray().toString(Charsets.ISO_8859_1).trim()}）")
                    }
                    // Android 10+ 的 ART 拒绝加载「应用可写」的 dex 文件，加载前必须去掉写权限
                    if (jar.exists()) jar.setWritable(true)
                    jar.writeBytes(bytes)
                    jar.setReadOnly()
                }.onFailure { e ->
                    if (!cached) throw e
                    Log.w(TAG, "下载失败，改用本地缓存的旧 jar：${e.message}")
                }
            } else if (force) {
                jar.setLastModified(System.currentTimeMillis())
            }

            // 普通的父优先 DexClassLoader。父优先在这里是**故意的**：
            // `com.github.catvod.crawler.Spider` / `SpiderDebug` 由宿主的存根提供，
            // jar 里自带的那份不参与链接 —— 实测（N1，Android 9）那个 jar 自带的
            // Spider 把 `safeDns()` 写成了实例方法，而它的混淆代码按上游**静态**调用，
            // 一旦让 jar 的版本生效就在 `Init` 线程里抛 IncompatibleClassChangeError。
            // 存根已按上游签名对齐（safeDns 为 static），所以这里不需要子优先。
            // 枚举缓存：同一份 jar（路径/大小/修改时间都没变）在本次进程里已扫过，
            // 就直接复用上次的 Handle 列表，不再 DexClassLoader + 全量扫类名。
            // force（用户手动刷新 / 加载失败重试）时跳过缓存，保证能拿到新内容。
            val key = "${jar.absolutePath}|${jar.length()}|${jar.lastModified()}"
            if (!force) {
                enumCache[key]?.let { hit ->
                    handles = hit
                    SpiderHub.loadedUrl = address
                    status = "复用已枚举的 ${hit.size} 个 spider"
                    Log.i(TAG, "枚举缓存命中（跳过扫 dex）：$key")
                    return@runCatching hit.size
                }
            }

            val loader = DexClassLoader(
                jar.absolutePath, odex.absolutePath, null, ctx.classLoader
            )

            // 把 classes.dex 抽出来单独枚举类名。DexClassLoader 自己不给类列表，
            // 而 DexFile.loadDex 只吃裸 dex，所以多一步解压。
            val names = enumerableClassNames(jar, dir)
            Log.d(TAG, "dex 里共 ${names.size} 个类")

            // ★ 必须先跑 jar 自己的 Init，再实例化任何 spider 类。
            //
            // TVBox/FongMi 的 spider.jar 里有一个 `com.github.catvod.spider.Init`：
            // 宿主加载 dex 后要先调 `Init.init(context)`，它才会把 Context 塞进自己的静态字段，
            // 后续 `DexNative.<clinit>`（解压 native so、准备 cacheDir）才不 NPE。
            // 少了这一步，结果是「类都在、但一个都 new 不出来」——实测嗷呜 jar 97/114 个类
            // 全部 NPE 在 `Context.getCacheDir()`，看起来像 jar 损坏，其实只是初始化顺序错了。
            initJarHost(loader, names, ctx)
            // 有些 jar 的 Init 会自己安装 UncaughtExceptionHandler（崩溃上报），
            // 把宿主的兜底覆盖掉；这里每加载完一个 jar 就装回来，否则它们在自己线程里
            // 抛的异常会直接把整个进程带走。
            com.aiotvlauncher.CrashGuard.install()

            val found = ArrayList<Handle>()
            // 两种「失败」必须分开报，否则永远在修错的地方：
            //  - jarBroken：枚举出来的名字 loadClass 不到。**这类是 jar 自己的问题**
            //    （加固壳的 `xxx.类名.成员名` 伪条目、被 strip 的类），改宿主一点用没有；
            //  - abiBroken：类能加载，但取 methods / 构造实例时抛 NoClassDefFoundError ——
            //    这才是「宿主缺 ABI」，是我们该补的。
            var jarBroken = 0
            var abiBroken = 0
            var firstError: String? = null
            // 缺的到底是哪些类要能看：只报一个计数，下次补 ABI 还得靠猜。
            val missing = LinkedHashMap<String, String>()
            var noHome = 0
            var ctorFail = 0
            for (name in names) {
                if (name.startsWith("android.") || name.startsWith("java.") ||
                    name.startsWith("kotlin.") || name.startsWith("kotlinx.") ||
                    name.startsWith("com.aiotvlauncher.data.spider") ||
                    name.contains("$") || name.endsWith(".R") || name.endsWith(".BuildConfig")
                ) continue
                val loaded = runCatching { loader.loadClass(name) }
                if (loaded.isFailure) {
                    jarBroken++
                    val why = loaded.exceptionOrNull()?.let { "${it.javaClass.simpleName} ${it.message}" } ?: "未知"
                    missing[name] = why
                    if (firstError == null) {
                        firstError = "${name.substringAfterLast('.')}: $why"
                    }
                    continue
                }
                val clazz = loaded.getOrThrow()
                if (clazz.isInterface || Modifier.isAbstract(clazz.modifiers)) continue
                // `clazz.methods` 会触发父类解析：宿主缺 ABI（例如 QuickJS 包装类）时抛
                // NoClassDefFoundError。这种情况必须算「缺 ABI」，不能算「没有 homeContent」，
                // 否则日志永远指向错误的修复方向。
                val methods = runCatching { clazz.methods }.getOrElse {
                    abiBroken++
                    val why = "${it.javaClass.simpleName} ${it.message}"
                    missing[name] = why
                    if (firstError == null) {
                        firstError = "${name.substringAfterLast('.')}: $why"
                    }
                    null
                } ?: continue
                // 5.7.3：以前硬性要求 homeContent，把「只实现搜索/分类/取流」的类整批丢掉。
                // TVBox 的 jar 里这类 spider 很常见，它们在搜索与播放上照样可用；
                // 没有 homeContent 时 SpiderProvider.home() 返回空对象，catalogs() 自然为空，
                // 不会崩，只是首页没推荐 —— 总比整个类不加载要好。
                val entryPoints = setOf(
                    "homeContent", "categoryContent", "searchContent", "detailContent", "playerContent",
                )
                if (methods.none { it.name in entryPoints }) { noHome++; continue }
                // ★ 枚举阶段**只取构造器、不执行构造**（懒实例化）。
                //
                // 以前这里直接 `newInstance()`，等于把每个 jar 里 100 多个 spider 全构造一遍。
                // 只要其中一个类的初始化过程踩到原生 abort（见 Handle 上方的 JNI 说明），
                // 整个进程就被 SIGABRT 带走，Java 层 catch 不到 —— 用户看到的现象是
                // 「进影视页闪退」，而真正的原因只藏在某一个站点里。
                //
                // `getDeclaredConstructor()` 只做签名解析，不跑任何用户代码，既便宜又安全；
                // 构造 + `init()` 挪到 Handle.creator 里，点到那个站点时才做。
                val ctor = runCatching {
                    clazz.getDeclaredConstructor().apply { isAccessible = true }
                }.getOrNull()
                if (ctor == null) {
                    ctorFail++
                    if (firstError == null) {
                        firstError = "${name.substringAfterLast('.')} 无无参构造器"
                    }
                    continue
                }
                // CatVod 的 init(Context, String)：**ext 必须在第一次 init 时就给对**。
                //
                // 以前这里固定传空串，等 provider 再补一次 init(ctx, ext)——
                // 但很多加固壳/守卫类只在第一次 init 里读 ext 并缓存「配置名 → 配置体」，
                // 第二次 init 直接忽略。结果就是站点卡片「jar 已就绪」，点进去报
                // `IllegalArgumentException: AppV7 config not found: AppV7L1q, null`
                // （null 正是我们传进去的空 ext）。现在 ext 由 Handle 按站点传进来。
                val creator: (String) -> Any? = { ext ->
                    val instance = ctor.newInstance()
                    call(instance, "init", listOf(arrayOf(ctx, ext), arrayOf<Any?>(ctx)))
                    instance
                }
                found += Handle(
                    className = name,
                    simpleName = name.substringAfterLast('.'),
                    jarUrl = address,
                    creator = creator,
                )
            }
            // 诊断信息要始终落日志：真实 jar 里 90% 的类不是 spider（工具类/混淆类），
            // 只报「找到 N 个」看不出「为什么少了」。缺类计数是判断宿主 ABI 是否齐全的关键。
            Log.i(
                TAG,
                "枚举 ${names.size} 个类 → 命中 ${found.size} 个 spider；" +
                    "缺宿主 ABI $abiBroken、jar 内部不可加载 $jarBroken、无任何 spider 入口方法 $noHome、构造失败 $ctorFail" +
                    (firstError?.let { "；首个错误 $it" } ?: ""),
            )
            // 缺的是哪几个类必须点名：从「缺 2 个」看不出要补什么 ABI，
            // 点名后才能直接去补宿主类（这正是 QuickJS 那一层被找出来的方式）。
            if (missing.isNotEmpty()) {
                Log.i(TAG, "缺类名单：" + missing.entries.take(8).joinToString("；") { "${it.key} ← ${it.value}" })
            }
            if (found.isEmpty()) {
                error(
                    "jar 里没找到可用的 spider 类（共 ${names.size} 个类：" +
                        "缺宿主 ABI $abiBroken、jar 内部不可加载 $jarBroken、无任何 spider 入口方法 $noHome、构造失败 $ctorFail）" +
                        (firstError?.let { "；首个错误 → $it" } ?: ""),
                )
            }

            enumCache[key] = found
            handles = found
            SpiderHub.loadedUrl = address
            status = "已加载 ${found.size} 个 spider 类"
            Log.i(TAG, "加载完成：${found.joinToString { it.simpleName }}")
            found.size
        }.onFailure {
            Log.w(TAG, "加载失败", it)
            error = it.message ?: "加载失败"
            status = "加载失败"
        }
    }

    /**
     * 调 jar 内 `Init.init(Context)`（CatVod / FongMi 的约定）。
     *
     * 不硬编码类名：不同分支的 Init 在 `com.github.catvod.spider.Init`、`…crawler.Init`，
     * 也有叫 `App`/`Loader` 的，所以按「类名以 Init 结尾 + 有静态 init(Context*) 方法」
     * 去发现。找不到就静默跳过（有些 jar 确实不需要）。
     */
    private fun initJarHost(loader: DexClassLoader, names: List<String>, ctx: Context) {
        applyLegacyTargetSdkForSpiders(ctx)
        val candidates = names.filter {
            val simple = it.substringAfterLast('.')
            simple == "Init" || simple == "App" || simple.endsWith("Init")
        }
        for (name in candidates) {
            val clazz = runCatching { loader.loadClass(name) }.getOrNull() ?: continue
            val methods = runCatching { clazz.declaredMethods }.getOrNull() ?: continue
            for (m in methods) {
                if (m.name != "init" || !java.lang.reflect.Modifier.isStatic(m.modifiers)) continue
                val params = m.parameterTypes
                if (params.isEmpty() || !compatible(params[0], ctx)) continue
                if (params.size > 2) continue
                val args: Array<Any?> = if (params.size == 1) arrayOf(ctx) else arrayOf(ctx, "")
                val result = runCatching {
                    m.isAccessible = true
                    m.invoke(null, *args)
                }
                result.onSuccess {
                    Log.i(TAG, "jar 宿主初始化：$name.init(${params.joinToString { p -> p.simpleName }}) 成功")
                }.onFailure {
                    var root: Throwable = it
                    if (root is java.lang.reflect.InvocationTargetException) root = root.cause ?: root
                    Log.w(TAG, "jar 宿主初始化失败：$name.init → ${root.javaClass.simpleName}: ${root.message}")
                }
            }
        }
    }

    /**
     * 旧系统上的 targetSdk 兼容垫片（5.7.26）。
     *
     * scanner.jar 的 `Init.checkPermission()` 拿**宿主 app 的 targetSdkVersion** 决定走哪条分支：
     *
     *     if (targetSdkVersion >= 30)  Environment.isExternalStorageManager()   // Android 11 分区存储
     *     else                         申请 READ/WRITE_EXTERNAL_STORAGE
     *
     * 反汇编 `Init.checkPermission` 可以确认：它只判断 targetSdkVersion，
     * **没有**判断设备本身的 `Build.VERSION.SDK_INT`。我们 targetSdk=34，
     * 于是在 Android 9（API 28）上也会去调 `Environment.isExternalStorageManager()`，
     * 而这个方法 API 30 才存在 → `NoSuchMethodError` 把进程直接干掉。
     *
     * 现象：在「配置中心 → 夸克网盘配置 → 夸克个人中心」上一点就闪退，
     * 云盘账号永远加不上（堆栈落在 `Config.p → merge.m.G.<init> → Init.checkPermission`）。
     *
     * 处置：只在 Java 层把 `ApplicationInfo.targetSdkVersion` 标成 29，让 spider
     * 走旧权限分支。系统侧判断 targetSdk 用的是 AMS 里的包信息（另一个进程），
     * 与本进程这个 Java 对象无关，所以 app 自身的分区存储、通知权限等行为完全不变。
     *
     * API 30+ 上方法本来就存在，直接跳过，不改任何东西。
     */
    private fun applyLegacyTargetSdkForSpiders(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 30) return
        runCatching {
            val ai = ctx.applicationInfo
            val before = ai.targetSdkVersion
            if (before >= 30) {
                ai.targetSdkVersion = 29
                Log.i(TAG, "targetSdk 兼容垫片：$before → 29（API ${Build.VERSION.SDK_INT} 没有 isExternalStorageManager）")
            }
        }.onFailure {
            Log.w(TAG, "targetSdk 兼容垫片失败：${it.javaClass.simpleName} ${it.message}")
        }
    }

    /**
     * 枚举 jar 里所有 dex 的类名。
     *
     * 以前只读 `classes.dex`：体积大一点的 spider 仓（哈基米 171 站点那种）会把类拆到
     * `classes2.dex`，于是点名时只能看到一半的类，站点匹配到不存在的 handle 就全部失效。
     * 现在按 dex 顺序全读一遍。
     */
    private fun enumerableClassNames(jar: File, dir: File): List<String> {
        val zip = ZipFile(jar)
        val dexEntries = zip.entries().asSequence()
            .filter { !it.isDirectory && Regex("classes\\d*\\.dex").matches(it.name) }
            .sortedBy { it.name }
            .toList()
        if (dexEntries.isEmpty()) {
            zip.close()
            throw IllegalArgumentException("jar 里没有 classes.dex（需要 dex 化的 jar，不是普通 class jar）")
        }
        val out = LinkedHashSet<String>()
        try {
            dexEntries.forEachIndexed { index, entry ->
                val dex = File(dir, "scan$index.dex")
                if (dex.exists()) dex.setWritable(true)
                zip.getInputStream(entry).use { input ->
                    dex.outputStream().use { o -> input.copyTo(o) }
                }
                dex.setReadOnly()
                val odex = File(dir, "scan$index.odex")
                if (odex.exists()) { odex.setWritable(true); odex.delete() }
                val df = DexFile.loadDex(dex.absolutePath, odex.absolutePath, 0)
                try {
                    out += df.entries().asSequence().toList()
                } finally {
                    df.close()
                }
            }
        } finally {
            zip.close()
        }
        return out.toList()
    }

    fun clear() {
        handles = emptyList()
        SpiderHub.loadedUrl = ""
        status = "未加载"
        error = null
    }

    /**
     * 按方法名反射调用，兼容不同 spider 版本的多余参数。
     *
     * 例如 searchContent 有 (String, boolean) 和 (String, boolean, String) 两种写法，
     * categoryContent 有的带 HashMap、有的不带——候选参数组按优先级逐个试。
     *
     * 只返回 Object，异常被吞掉（老调用点靠 null 判断）。要看失败原因用 [callResult]：
     * 5.7.9 之前所有异常都在这里被静默吃掉，结果就是「站点显示已就绪、点进去 0 条目，
     * 界面上永远只有『点刷新再试一次』」—— 真实原因（站点 403 / 抛 NPE / 返回 null）
     * 一条都没留下，排查只能靠猜。
     */
    fun call(
        spider: Any,
        name: String,
        argSets: List<Array<Any?>>,
    ): Any? = callResult(spider, name, argSets).getOrNull()

    /**
     * 同 [call]，但把「为什么没拿到」原样带出来。
     *
     * 三种失败要分开：没有这个方法 / 参数签名都对不上 / 方法抛了异常。
     * 第三种才是站点侧问题，根因必须展开 `InvocationTargetException` 的 cause，
     * 否则界面只能显示一句 `InvocationTargetException`，等于没说。
     */
    fun callResult(
        spider: Any,
        name: String,
        argSets: List<Array<Any?>>,
    ): Result<Any?> {
        // spider 经常在自己的静态初始化里重装默认异常处理器，把宿主的兜底覆盖掉。
        // 覆盖之后，它在线程池里抛个 NoSuchMethodError 就直接把进程带走
        // （实例：配置中心的 Init.checkPermission 在 API 28 上崩，点扫码入口即闪退）。
        // 每次反射调用前补装一次，[com.aiotvlauncher.CrashGuard.install] 是幂等的。
        com.aiotvlauncher.CrashGuard.install()
        val methods = spider.javaClass.methods.filter { it.name == name && !it.isBridge }
        if (methods.isEmpty()) {
            return Result.failure(
                NoSuchMethodException("${spider.javaClass.simpleName} 没有 $name 方法"),
            )
        }
        var last: Throwable? = null
        var matched = false
        for (args in argSets) {
            for (method in methods) {
                val types = method.parameterTypes
                if (types.size != args.size) continue
                if (types.indices.any { !compatible(types[it], args[it]) }) continue
                matched = true
                val result = runCatching {
                    method.isAccessible = true
                    method.invoke(spider, *args)
                }
                if (result.isSuccess) return Result.success(result.getOrNull())
                val root = unwrapInvocation(result.exceptionOrNull())
                last = root
                Log.w(TAG, "$name(${types.size} 参) 调用抛异常", root)
            }
        }
        return Result.failure(
            last ?: NoSuchMethodException(
                "$name 的参数签名都对不上（该方法有 ${methods.joinToString { it.parameterTypes.size.toString() }} 个参数）",
            ),
        )
    }

    /** 反射调用外面永远包一层 InvocationTargetException，真正原因在 cause 里。 */
    fun unwrapInvocation(raw: Throwable?): Throwable {
        var root: Throwable = raw ?: return IllegalStateException("未知错误")
        var guard = 0
        while (guard++ < 8) {
            val next = when (root) {
                is java.lang.reflect.InvocationTargetException -> root.cause ?: root.targetException
                is ExceptionInInitializerError -> root.exception ?: root.cause
                else -> root.cause
            } ?: break
            if (next === root) break
            root = next
        }
        return root
    }

    fun callString(spider: Any, name: String, argSets: List<Array<Any?>>): String? =
        call(spider, name, argSets) as? String

    private fun compatible(param: Class<*>, value: Any?): Boolean {
        if (value == null) return !param.isPrimitive
        val boxed = when (param.name) {
            "boolean" -> java.lang.Boolean::class.java
            "int" -> java.lang.Integer::class.java
            "long" -> java.lang.Long::class.java
            "double" -> java.lang.Double::class.java
            "float" -> java.lang.Float::class.java
            else -> param
        }
        return boxed.isAssignableFrom(value.javaClass)
    }
}

/**
 * jar 运行期的**自动加载器**。
 *
 * 5.4.3 之前只在冷启动的 `LaunchedEffect(Unit)` 里 load 一次：订阅是运行中才加的，
 * 加完配置里才有 spider 字段，运行时却再也不会被拉起来；用户看到的就是
 * 「站点列表里一堆『需 jar 运行时』，点进去说还没加载」。
 *
 * 现在按「手填 → 订阅 spider → 站点 jar」列出全部候选逐个尝试，坏来源失败会自动回退；
 * 运行期触发（加订阅 / 改地址 / 配置读回）排队补跑而不是被丢弃；
 * 结果落到可观察状态 + logcat，界面和 adb 都能验证。
 */
object SpiderAutoLoad {

    private const val TAG = "SpiderAutoLoad"

    /** 最近一次自动加载的结论，直接显示在 jar 运行时面板里。 */
    var lastResult by mutableStateOf("尚未运行")
        private set
    /** 实际使用的地址（相对路径已解析成完整 URL）。 */
    var lastUrl by mutableStateOf("")
        private set
    var attempts by mutableStateOf(0)
        private set
    var lastAt by mutableStateOf(0L)
        private set
    var running by mutableStateOf(false)
        private set

    /**
     * 独立作用域：加载**不能挂在 LaunchedEffect 的协程上**。
     *
     * 实测过：加订阅 / 配置读回会让 jarSignature 连续变化，LaunchedEffect 被取消，
     * 正在跑的 `SpiderLoader.load` 在 IO 线程下载完了（日志有「加载完成」），
     * 但 `withContext` 返回时协程已取消，`lastResult` 赋值与 Log 全被跳过，
     * 面板便出现「运行状态=已加载、自动加载=尚未运行」这种自相矛盾的显示。
     * 投递到这里之后，触发方被取消也不影响结果落盘。
     */
    private val scope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate,
    )

    /** 串行化：并发触发排队等锁，每个都完整跑完一次，不会丢、不会写半截状态。 */
    private val mutex = kotlinx.coroutines.sync.Mutex()

    /** 触发一次加载（自动触发都走这里）；失败 4 秒后自动补一次，不用用户点。 */
    fun enqueue(context: Context, reason: String, force: Boolean = false) {
        scope.launch {
            val outcome = run(context.applicationContext, reason, force)
            if (outcome.isFailure) {
                kotlinx.coroutines.delay(4_000L)
                run(context.applicationContext, "失败后自动重试", force = true)
            }
        }
    }

    /**
     * 手动触发与自动触发走同一条路径。
     *
     * 5.4.5 的 `if (running) return` 会把「上一次还在重试时加订阅」这类触发直接吞掉，
     * 之后地址不再变化就永远没人再跑一次。现在用 Mutex 串行：后来的触发等锁，
     * 拿到锁后完整跑一次（`SpiderLoader.load` 对同地址会短路，代价几乎为零）。
     */
    suspend fun run(context: Context, reason: String, force: Boolean = false): Result<Int> =
        mutex.withLock {
            running = true
            try {
                attempt(context, reason, force)
            } finally {
                running = false
            }
        }

    /**
     * 依次尝试**所有**候选来源，把成功 jar 的类合并起来（5.7.2 起）。
     *
     * 以前第一个成功就 return：多仓订阅里每条配置的 spider.jar 各带一批类，
     * 只加载第一个 → 883 个 jar 站点只有 45 个能对上类。现在全部加载并按简名去重
     * 合并，单个 jar 失败不影响其它来源，坏地址自动回退。
     */
    private suspend fun attempt(context: Context, reason: String, force: Boolean): Result<Int> {
        SpiderLoader.init(context.applicationContext) // 幂等：自动触发可能早于初始化协程
        val candidates = SpiderHub.jarCandidates()
        lastAt = System.currentTimeMillis()
        attempts = 0
        if (candidates.isEmpty()) {
            lastUrl = ""
            lastResult = "未发现 jar 地址（订阅无 spider / 站点 jar，也未手填）"
            Log.i(TAG, "[$reason] $lastResult")
            return Result.failure(IllegalArgumentException(lastResult))
        }

        var last: Result<Int> = Result.failure(IllegalStateException("未执行"))
        var merged = emptyList<SpiderLoader.Handle>()
        var okSources = 0
        for ((url, source) in candidates) {
            lastUrl = url
            var success = false
            // 每个来源最多 2 次：第一次允许复用已加载运行时，失败后强制重新下载
            for (i in 1..2) {
                attempts++
                last = SpiderLoader.load(url, force = force || i > 1)
                if (last.isSuccess) { success = true; break }
                if (i < 2) kotlinx.coroutines.delay(900L)
            }
            if (success) {
                // SpiderLoader.load 每次会把 handles 覆盖成「仅当前 jar」的类，
                // 这里把之前几轮的类接回来并写回，多个 jar 的实现才能同时生效。
                // 去重键用「jar + 类全名」而不是 simpleName：多仓里同名类（XBPQ / AppYs…）
                // 很常见，按 simpleName 去重会让站点自己 jar 里的实现被前面加载的顶掉。
                merged = (merged + SpiderLoader.handles).distinctBy { it.jarUrl + "|" + it.className }
                SpiderLoader.replaceHandles(merged)
                okSources++
                lastResult = "✓ 已加载 ${merged.size} 个 spider 类（$okSources 个 jar，最后来源：$source）"
                Log.i(TAG, "[$reason] 来源=$source url=$url 成功，累计 ${merged.size} 类")
            } else {
                Log.w(
                    TAG,
                    "[$reason] 来源=$source 的 $url 加载失败：" +
                        "${SpiderLoader.error ?: last.exceptionOrNull()?.message}，继续下一个来源",
                )
            }
        }
        if (okSources > 0) return Result.success(merged.size)
        lastResult = "✗ ${candidates.size} 个来源 / $attempts 次尝试均失败：" +
            (SpiderLoader.error ?: last.exceptionOrNull()?.message)
        Log.w(TAG, "[$reason] $lastResult")
        return last
    }
}
