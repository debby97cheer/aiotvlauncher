package com.whl.quickjs.wrapper;

import com.aiotvlauncher.data.js.QuickJsBridge;

/**
 * QuickJS 上下文（宿主兼容层）。
 *
 * <p>jar 里 JsSpider 的典型写法：
 *
 * <pre>
 *   QuickJSContext ctx = QuickJSContext.create();
 *   JSObject global = ctx.getGlobalObject();
 *   global.setProperty("req", new JSFunction(ctx) {
 *       public Object call(Object[] args) { return http(args[0]); }
 *   });
 *   ctx.evaluate("var x = req('http://...')");
 * </pre>
 *
 * <p>这些调用点都是编译期写死的符号，宿主少一个就在这里 {@code NoClassDefFoundError} /
 * {@code NoSuchMethodError}。本类按 dex 反查出的引用清单逐项实现，
 * 底层引擎是 WebView（见 {@link QuickJsBridge}）。
 *
 * <p><b>线程要求</b>：{@code evaluate} / 属性读写必须从**非主线程**调用。QuickJS 的
 * 同步语义在这里靠「阻塞等主线程执行完」实现，从主线程调用会直接返回 null（不制造死锁）。
 */
public class QuickJSContext {

    /** 与真实库一致的 Console 接口（jar 里以 {@code QuickJSContext$Console} 引用）。 */
    public interface Console {
        void log(String message);

        void info(String message);

        void warn(String message);

        void error(String message);
    }

    private final long engine;
    private final String name;

    private volatile boolean destroyed;

    /** 真实库是 private 构造 + 静态 create()；这里保留私有，另给一个无参公开构造兜底。 */
    private QuickJSContext(long engine, String name) {
        this.engine = engine;
        this.name = name == null ? "" : name;
    }

    /**
     * 兜底构造：少数 jar 直接 {@code new QuickJSContext()}。
     * 真正的使用路径仍然是 {@link #create()}。
     */
    public QuickJSContext() {
        this(QuickJsBridge.INSTANCE.create("qjs"), "qjs");
    }

    public static QuickJSContext create() {
        return create("qjs");
    }

    public static QuickJSContext create(String name) {
        return new QuickJSContext(QuickJsBridge.INSTANCE.create(name), name);
    }

    public long getEngineId() {
        return engine;
    }

    public String getName() {
        return name;
    }

    public boolean isAlive() {
        return !destroyed && engine >= 0 && QuickJsBridge.INSTANCE.alive(engine);
    }

    /** 最近一次失败原因（面板展示用）。主线程调用也会写这里。 */
    public String getLastError() {
        return QuickJsBridge.INSTANCE.getLastError();
    }

    public void destroy() {
        if (destroyed) return;
        destroyed = true;
        QuickJsBridge.INSTANCE.destroy(engine);
    }

    // ═══════════════════ 求值 ═══════════════════

    /** 执行脚本并返回最后一个表达式的值。整型返回 Integer，小数返回 Double。 */
    public Object evaluate(String script) {
        if (!isAlive()) return null;
        return toJava(QuickJsBridge.INSTANCE.evaluate(engine, script));
    }

    /** {@code execute} 在真实库里是不带返回值的版本，这里等价于 evaluate。 */
    public Object execute(String script) {
        return evaluate(script);
    }

    /** 执行脚本但丢弃返回值 —— jar 里大量用这个跑初始化代码。 */
    public void evaluateVoid(String script) {
        evaluate(script);
    }

    // ═══════════════════ 全局对象 ═══════════════════

    public JSObject getGlobalObject() {
        long id = QuickJsBridge.INSTANCE.globalObject(engine);
        if (id < 0) return null;
        return new JSObject(this, engine, id);
    }

    public void set(String name, Object value) {
        if (!isAlive()) return;
        QuickJsBridge.INSTANCE.setGlobal(engine, name, toJs(value));
    }

    public Object get(String name) {
        if (!isAlive()) return null;
        return toJava(QuickJsBridge.INSTANCE.getGlobal(engine, name));
    }

    // ═══════════════════ 属性 ═══════════════════

    public void setProperty(Object obj, String name, Object value) {
        if (!isAlive()) return;
        if (obj instanceof JSValue) {
            long p = ((JSValue) obj).getPointer();
            if (p >= 0) {
                QuickJsBridge.INSTANCE.setProperty(engine, p, name, toJs(value));
                return;
            }
        }
        // obj 为 null / 不是 JS 引用：退化成设全局
        QuickJsBridge.INSTANCE.setGlobal(engine, name, toJs(value));
    }

    public Object getProperty(Object obj, String name) {
        if (!isAlive()) return null;
        if (obj instanceof JSValue) {
            long p = ((JSValue) obj).getPointer();
            if (p >= 0) return toJava(QuickJsBridge.INSTANCE.getProperty(engine, p, name));
        }
        return toJava(QuickJsBridge.INSTANCE.getGlobal(engine, name));
    }

    // ═══════════════════ 新建 ═══════════════════

    public JSObject newJSObject() {
        long id = QuickJsBridge.INSTANCE.newObject(engine);
        return id < 0 ? null : new JSObject(this, engine, id);
    }

    public JSArray newJSArray() {
        long id = QuickJsBridge.INSTANCE.newArray(engine);
        return id < 0 ? null : new JSArray(this, engine, id);
    }

    // ═══════════════════ Console / 限制 ═══════════════════

    public void setConsole(final Console console) {
        if (console == null || !isAlive()) return;
        installConsole("console.log", 0, console);
        installConsole("console.info", 1, console);
        installConsole("console.warn", 2, console);
        installConsole("console.error", 3, console);
    }

    private void installConsole(String path, final int level, final Console console) {
        QuickJsBridge.INSTANCE.registerFunction(engine, -1L, path, new JSFunction(this) {
            @Override
            public Object call(Object... args) {
                String message = join(args);
                switch (level) {
                    case 1:
                        console.info(message);
                        break;
                    case 2:
                        console.warn(message);
                        break;
                    case 3:
                        console.error(message);
                        break;
                    default:
                        console.log(message);
                }
                return null;
            }
        });
    }

    /** WebView 没有可调的栈深度，记录下来即可，不抛异常（jar 常在 init 里无条件调用）。 */
    public void setMaxStackSize(long size) {
    }

    /** WebView 不支持 ES module loader；保留方法避免 NoSuchMethodError。 */
    public void setModuleLoader(Object loader) {
    }

    /**
     * 兼容混淆后的方法名（jar 把 quickjs 调用点 proguard 过，落到这个名字上）。
     * 语义按「执行一段脚本 + console 回调」实现。
     */
    public Object a(Console console, Object[] args) {
        if (console != null) console.log(join(args));
        return null;
    }

    // ═══════════════════ 类型转换 ═══════════════════

    private Object toJava(Object value) {
        if (value instanceof QuickJsBridge.JSHandle) {
            QuickJsBridge.JSHandle h = (QuickJsBridge.JSHandle) value;
            String kind = h.getKind();
            if ("function".equals(kind)) return new JSFunction(this, h.getEngine(), h.getId());
            if ("array".equals(kind)) return new JSArray(this, h.getEngine(), h.getId());
            return new JSObject(this, h.getEngine(), h.getId());
        }
        return value;
    }

    private Object toJs(Object value) {
        if (value instanceof JSValue) {
            JSValue v = (JSValue) value;
            if (!v.isAlive()) return null;
            return new QuickJsBridge.JSHandle(v.engine, v.pointer, "object");
        }
        return value;
    }

    private static String join(Object[] args) {
        if (args == null || args.length == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args.length; i++) {
            if (i > 0) sb.append(' ');
            sb.append(args[i]);
        }
        return sb.toString();
    }
}
