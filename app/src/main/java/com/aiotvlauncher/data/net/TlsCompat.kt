package com.aiotvlauncher.data.net

import com.aiotvlauncher.data.net.TlsCompat
import android.content.Context
import android.os.Build
import com.aiotvlauncher.data.diag.LogFacade as Log
import okhttp3.OkHttpClient
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Android 5.0 / 6.0 的 TLS 兜底。
 *
 * 4.0 起 minSdk 降到 21，实测在 Android 6.0（API 23）上：
 * ```
 * DeskWeather: Open-Meteo 失败：Trust anchor for certification path not found.
 * ```
 * 原因是这些系统自带的根证书列表里**没有 ISRG Root X1**（Let's Encrypt 的根，
 * Android 7.1.1 才内置）。如今大量站点（Open-Meteo、GitHub Pages、部分采集站）
 * 都用 Let's Encrypt 签发的证书，低版本设备上会表现为"网络全挂了"。
 *
 * 做法：把 ISRG Root X1 打进 `res/raw`，在系统 TrustManager 之外**追加**这一个根，
 * 校验顺序仍是「系统优先，失败再试追加根」。只影响 API < 25，高版本完全走系统默认。
 */
object TlsCompat {

    private const val TAG = "TlsCompat"

    /** ISRG Root X1 是 Android 7.1.1（API 25）才内置的。 */
    private val NEEDS_EXTRA_ROOT = Build.VERSION.SDK_INT < 25

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cachedManager: X509TrustManager? = null

    @Volatile
    private var extraRoot: X509Certificate? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        // 系统级代理（模拟器/盒子上常见）也在这里接管，见 NetProxy
        NetProxy.init(context)
        // java.net 栈（HttpURLConnection / media3 的默认 Http 数据源）要单独补根，见 installGlobalHttps
        installGlobalHttps()
    }

    /**
     * 给 **java.net 栈**装上"系统根 + 追加根"的 SSL 工厂。
     *
     * 为什么必须动全局：内嵌的上游 Aerial 桌面自己取 Apple 的航拍影片
     * （`RangedHttpSource` 是 `URL().openConnection()`，media3 的 `DefaultHttpDataSource`
     * 底层也是 HttpURLConnection），这些代码不经过我们的 OkHttp Builder，
     * 自然也拿不到 [configure] 里的 sslSocketFactory。
     *
     * 而 `sylvan.apple.com` 的证书链是
     * `sylvan.apple.com → Apple Server Authentication CA → Apple Root CA`，
     * **Android 的系统证书库里没有 Apple Root CA**（实测 134 张根证书里没有），
     * 于是握手直接失败：
     * ```
     * AerialDiag: wallpaper film file not opened: RuntimeException
     * AerialDiag: wallpaper film file not opened through the app: SSLHandshakeException
     * ```
     * 表现就是"壁纸选了航拍，画面一直在那一帧不动"。
     *
     * 做法与 [trustManager] 一致：**先问系统**，系统不认才用追加的根（Apple Root CA /
     * ISRG Root X1）。不是"信任所有证书"，主机名校验、有效期校验照旧。
     * OkHttp 自己的客户端不受影响（它们用 Builder 上显式设置的 factory）。
     */
    fun installGlobalHttps() {
        val ctx = appContext ?: return
        runCatching {
            val system = systemTrustManager() ?: return@runCatching
            val extras = listOfNotNull(appleRootCert(ctx), extraRootCert(ctx))
            if (extras.isEmpty()) return@runCatching
            val merged = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) =
                    system.checkClientTrusted(chain, authType)

                override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                    try {
                        system.checkServerTrusted(chain, authType)
                    } catch (e: CertificateException) {
                        var last: CertificateException = e
                        for (cert in extras) {
                            val tm = singleRootManager(cert) ?: continue
                            try {
                                tm.checkServerTrusted(chain, authType)
                                return
                            } catch (e2: CertificateException) {
                                last = e2
                            }
                        }
                        throw last
                    }
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> =
                    system.acceptedIssuers + extras
            }
            val ssl = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(merged), SecureRandom())
            }
            // 只影响 java.net 的 HttpsURLConnection；主机名校验仍走系统默认实现。
            javax.net.ssl.HttpsURLConnection.setDefaultSSLSocketFactory(ssl.socketFactory)
            Log.i(TAG, "java.net 栈已追加根证书：Apple Root CA / ISRG Root X1")
        }.onFailure { Log.w(TAG, "全局 HTTPS 兜底未启用：${it.message}") }
    }

    private fun systemTrustManager(): X509TrustManager? = runCatching {
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(null as KeyStore?)
        }.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
    }.getOrNull()

    private fun singleRootManager(cert: X509Certificate): X509TrustManager? = runCatching {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        ks.setCertificateEntry("extra", cert)
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(ks)
        }.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
    }.getOrNull()

    /** Apple 的公共根（航拍影片走到 sylvan.apple.com）。 */
    private fun appleRootCert(ctx: Context): X509Certificate? = runCatching {
        ctx.resources.openRawResource(com.aiotvlauncher.R.raw.apple_root_ca).use { input ->
            (CertificateFactory.getInstance("X.509").generateCertificate(input) as X509Certificate)
        }
    }.getOrElse {
        Log.w(TAG, "Apple 根证书读取失败：${it.message}")
        null
    }

    /**
     * 统一的 Builder 入口。
     *
     * 所有网络层（采集站、短剧源、下载器、图片加载）都从这里拿 Builder，
     * 避免再出现「某个模块单独 new 了一个 OkHttpClient，于是低版本上只有它连不上」。
     */
    fun builder(): OkHttpClient.Builder = configure(OkHttpClient.Builder())

    fun configure(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        // 代理优先挂上：这一步在**所有** API 版本都要做，不能跟着 TLS 兜底一起被
        // `if (!NEEDS_EXTRA_ROOT) return` 短路掉 —— 否则高版本设备上、以及 Coil 的
        // 图片客户端都拿不到代理（表现：能搜到内容但封面全白）。
        val withProxy = NetProxy.apply(builder)
        // 5.7.19：统一挂上 DNS 兜底。这里是全应用唯一的 OkHttp Builder 出口
        //（扩展 NetworkHelper、Coil 图床、采集站、NiceHttp、阅读/短剧全都走它），
        // 只要挂一次，被本机 hosts 屏蔽的域名在所有链路上都能自愈。
        // 系统解析正常时 DohDns 直接原样返回，不产生任何额外请求。
        val withDns = withProxy.dns(DohDns)
        if (!NEEDS_EXTRA_ROOT) return withDns
        val tm = trustManager() ?: return withDns
        return runCatching {
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf(tm), SecureRandom())
            withDns.sslSocketFactory(ctx.socketFactory, tm)
        }.getOrElse {
            Log.w(TAG, "TLS 兜底未启用：${it.message}")
            withDns
        }
    }

    private fun trustManager(): X509TrustManager? {
        cachedManager?.let { return it }
        synchronized(this) {
            cachedManager?.let { return it }
            val ctx = appContext ?: return null
            val system = runCatching {
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                    init(null as KeyStore?)
                }.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            }.getOrNull() ?: return null
            val extra = extraRootCert(ctx)
            if (extra == null) {
                cachedManager = system
                return system
            }
            val merged = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) =
                    system.checkClientTrusted(chain, authType)

                override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                    try {
                        system.checkServerTrusted(chain, authType)
                    } catch (e: CertificateException) {
                        // 系统不认，再用追加根校验一次；仍失败就把原始异常抛出去
                        val extraTm = extraManager(ctx, extra)
                        if (extraTm != null) extraTm.checkServerTrusted(chain, authType) else throw e
                    }
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> =
                    system.acceptedIssuers + arrayOf(extra)
            }
            cachedManager = merged
            return merged
        }
    }

    private fun extraManager(ctx: Context, cert: X509Certificate): X509TrustManager? = runCatching {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        ks.setCertificateEntry("isrg-root-x1", cert)
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(ks)
        }.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
    }.getOrNull()

    private fun extraRootCert(ctx: Context): X509Certificate? {
        extraRoot?.let { return it }
        return runCatching {
            ctx.resources.openRawResource(com.aiotvlauncher.R.raw.isrg_root_x1).use { input ->
                (CertificateFactory.getInstance("X.509").generateCertificate(input) as X509Certificate)
            }.also { extraRoot = it }
        }.getOrElse {
            Log.w(TAG, "根证书读取失败：${it.message}")
            null
        }
    }
}
