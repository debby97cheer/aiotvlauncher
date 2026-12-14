package com.whl.quickjs.wrapper;

/**
 * QuickJS 值基类（宿主兼容层）。
 *
 * <p>真实实现来自 quickjs-android，它的 JSValue 持有一个 native pointer。
 * 这里换成「引擎 id + 对象 id」，id 指向 WebView 里的 {@code window.__qjsObjs[]}。
 * 对 jar 而言行为一致：它只关心 {@code getString()} / {@code release()} 这类方法存在且签名对。
 *
 * <p>为什么需要这整套类见 {@code QuickJsBridge} 的注释：jar 里的 JsSpider 直接
 * {@code extends}/调用这些类，宿主缺一个就 {@code NoClassDefFoundError}。
 */
public class JSValue {

    public static final int TYPE_UNDEFINED = 0;
    public static final int TYPE_NULL = 1;
    public static final int TYPE_BOOLEAN = 2;
    public static final int TYPE_NUMBER = 3;
    public static final int TYPE_STRING = 4;
    public static final int TYPE_OBJECT = 5;
    public static final int TYPE_ARRAY = 6;
    public static final int TYPE_FUNCTION = 7;

    protected final QuickJSContext context;

    /** 引擎 id，-1 表示不来自 JS（纯 Java 实现的函数）。 */
    protected final long engine;

    /** JS 侧对象 id，-1 表示纯 Java 对象。 */
    protected final long pointer;

    protected JSValue(QuickJSContext context, long engine, long pointer) {
        this.context = context;
        this.engine = engine;
        this.pointer = pointer;
    }

    public QuickJSContext getContext() {
        return context;
    }

    public long getPointer() {
        return pointer;
    }

    /** 是否是一个真实的 JS 引用（而不是 Java 侧伪造的壳）。 */
    public boolean isAlive() {
        return engine >= 0 && pointer >= 0;
    }

    public int getType() {
        if (!isAlive()) return TYPE_UNDEFINED;
        String t = com.aiotvlauncher.data.js.QuickJsBridge.INSTANCE.typeOf(engine, pointer);
        switch (t == null ? "undefined" : t) {
            case "boolean": return TYPE_BOOLEAN;
            case "number": return TYPE_NUMBER;
            case "string": return TYPE_STRING;
            case "function": return TYPE_FUNCTION;
            case "object": return TYPE_OBJECT;
            case "undefined": return TYPE_UNDEFINED;
            default: return TYPE_OBJECT;
        }
    }

    public String stringify() {
        if (!isAlive()) return "undefined";
        return com.aiotvlauncher.data.js.QuickJsBridge.INSTANCE.stringify(engine, pointer);
    }

    public boolean isUndefined() {
        return getType() == TYPE_UNDEFINED;
    }

    public boolean isNull() {
        return getType() == TYPE_NULL;
    }

    public boolean isFunction() {
        return getType() == TYPE_FUNCTION;
    }

    public boolean isArray() {
        return getType() == TYPE_ARRAY;
    }

    public void release() {
        if (isAlive()) {
            com.aiotvlauncher.data.js.QuickJsBridge.INSTANCE.release(engine, pointer);
        }
    }

    @Override
    public String toString() {
        return stringify();
    }
}
