package com.whl.quickjs.wrapper;

import com.aiotvlauncher.data.js.QuickJsBridge;

/**
 * JS 函数。
 *
 * <p>两种用法，靠 {@link #isAlive()} 区分：
 *
 * <ul>
 *   <li><b>JS 侧函数句柄</b>（{@code evaluate("...=>...")} 的返回值）：{@code call} 回到 JS 里执行；</li>
 *   <li><b>Java 侧实现</b>（{@code new JSFunction(ctx) { @Override public Object call(Object[] a) {...} }}）：
 *       子类覆盖 {@code call}，宿主把它注册成 JS 函数（CatVod 的 JsSpider 就是这样提供
 *       {@code req} / {@code base64} / {@code getCookie} 这些工具的）。</li>
 * </ul>
 *
 * <p>构造函数只收 {@link QuickJSContext}，是刻意的：真实库就是这个签名，
 * jar 里的匿名子类是按它编译的，多一个参数类就加载不了。
 */
public class JSFunction extends JSValue {

    /** 纯 Java 实现的函数：没有 JS 句柄。 */
    public JSFunction(QuickJSContext context) {
        super(context, -1L, -1L);
    }

    /** JS 侧的函句柄（内部用）。 */
    public JSFunction(QuickJSContext context, long engine, long pointer) {
        super(context, engine, pointer);
    }

    /**
     * 调用。子类覆盖它就变成 Java 实现；不覆盖则回调到 JS。
     *
     * <p>用 varargs 而不是 {@code Object[]}：jar 里两种写法都有，
     * 而 Java 的 {@code Object...} 与 {@code Object[]} 是同一个方法签名，两边都覆盖得上。
     */
    public Object call(Object... args) {
        if (!isAlive()) return null;
        return QuickJsBridge.INSTANCE.callFunction(engine, pointer, args == null ? new Object[0] : args);
    }

    /** 便捷入口：不带参数调用。 */
    public Object call() {
        return call(new Object[0]);
    }
}
