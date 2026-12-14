package com.github.catvod.crawler;

import android.content.Context;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import okhttp3.Dns;
import okhttp3.OkHttpClient;

/**
 * TVBox / FongMi 生态的 spider 基类（宿主侧实现）。
 *
 * ## 为什么必须有这个类
 *
 * 真实 spider.jar 里的每一个站点类都写成 `class Xxx extends com.github.catvod.crawler.Spider`。
 * DexClassLoader 加载 `Xxx` 时，JVM/ART 必须能解析它的父类；父类不在任何 classpath 上，
 * 链接阶段就抛 `NoClassDefFoundError`，类连"实例化"这一步都到不了 —— 于是不管 jar 里
 * 有多少个 spider，加载器枚举出来的可用类永远是 0 个，界面显示"需 jar 运行时"。
 *
 * 这也是「加了订阅仍看不了片」的真正原因：不是网络、不是解析，是宿主缺了 ABI。
 *
 * ## 方法签名必须逐字对齐
 *
 * jar 里的子类 `@Override` 的方法名/参数/返回值都是编译期写死的。少一个方法，子类就不会
 * 覆盖到它，父类的空实现被调用（表现为一进站点就空白）；签名写错，则直接
 * `NoSuchMethodError`。这里的清单是从 jar 的 method_ids 表里反查出来的
 * （见 tools/dex_host_api.py），不是凭印象写的。
 */
public abstract class Spider {

    protected Context context;

    protected String extend = "";

    public Spider() {
    }

    public void init(Context context) throws Exception {
        this.context = context;
    }

    public void init(Context context, String extend) throws Exception {
        this.context = context;
        this.extend = extend == null ? "" : extend;
        init(context);
    }

    public String homeContent(boolean filter) throws Exception {
        return "";
    }

    public String homeVideoContent() throws Exception {
        return "";
    }

    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend)
            throws Exception {
        return "";
    }

    public String detailContent(List<String> ids) throws Exception {
        return "";
    }

    public String searchContent(String key, boolean quick) throws Exception {
        return "";
    }

    public String searchContent(String key, boolean quick, String pg) throws Exception {
        return "";
    }

    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        return "";
    }

    public String liveContent(String url) throws Exception {
        return "";
    }

    public String action(String action) throws Exception {
        return "";
    }

    public Object[] proxyLocal(Map<String, String> params) throws Exception {
        return null;
    }

    public boolean isVideoFormat(String url) {
        return false;
    }

    public boolean manualVideoCheck() {
        return false;
    }

    public void destroy() {
    }

    /** 子类常直接用 `client()` 发请求；复用 App 自己的 OkHttpClient（同一套代理/超时）。 */
    public OkHttpClient client() {
        return com.aiotvlauncher.data.spider.HostBridge.okHttpClient();
    }

    /**
     * 少数 spider 会换 DNS 绕污染，默认系统 DNS 即可。
     *
     * ★ **必须是 static**。上游 `com.github.catvod.crawler.Spider` 里它就是
     * `public static Dns safeDns()`，jar 里的混淆代码（`merge.k.b` 之类）按静态方式调用。
     * 写成实例方法会直接抛：
     *
     * ```
     * IncompatibleClassChangeError: The method 'okhttp3.Dns Spider.safeDns()'
     *   was expected to be of type static but instead was found to be of type virtual
     * ```
     *
     * 这个异常发生在 jar 自建的 `Init` 线程里，没人接 —— Android 会把整个进程杀掉，
     * 表现为「一进影视页 App 就没了」。实测 N1 + Android 9 上必现。
     */
    public static Dns safeDns() {
        return Dns.SYSTEM;
    }
}
