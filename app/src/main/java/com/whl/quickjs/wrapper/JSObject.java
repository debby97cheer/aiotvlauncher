package com.whl.quickjs.wrapper;

import com.aiotvlauncher.data.js.QuickJsBridge;

import java.lang.reflect.Method;

/**
 * JS 对象引用（宿主兼容层）。
 *
 * <p>不是一个快照，而是一个句柄：{@link #pointer} 指向 WebView 里
 * {@code window.__qjsObjs[id]} 的对象本体，所以多次 {@code getProperty} 看到的是同一个对象，
 * {@code setProperty} 也会被后续脚本读到 —— 和 QuickJS 的引用语义一致。
 */
public class JSObject extends QuickJSObject {

    public JSObject(QuickJSContext context, long engine, long pointer) {
        super(context, engine, pointer);
    }

    @Override
    public Object getProperty(String name) {
        if (!isAlive()) return null;
        return QuickJsBridge.INSTANCE.getProperty(engine, pointer, name);
    }

    @Override
    public void setProperty(String name, Object value) {
        if (!isAlive()) return;
        QuickJsBridge.INSTANCE.setProperty(engine, pointer, name, value);
    }

    /**
     * 取属性并转成字符串。
     *
     * <p>jar 里大量 {@code obj.getString("url")} 这种写法（比 getProperty 少一次强转）。
     * 属性不存在时返回 null 而不是 "null" —— 上游普遍用 {@code if (s == null)} 判断。
     */
    public String getString(String name) {
        Object value = getProperty(name);
        if (value == null) return null;
        if (value instanceof String) return (String) value;
        return String.valueOf(value);
    }

    public String[] getOwnPropertyNames() {
        if (!isAlive()) return new String[0];
        return QuickJsBridge.INSTANCE.keys(engine, pointer);
    }

    /** 把这个对象当函数调。非函数对象在 JS 侧会返回 undefined。 */
    public Object call(Object[] args) {
        if (!isAlive()) return null;
        return QuickJsBridge.INSTANCE.callFunction(engine, pointer, args == null ? new Object[0] : args);
    }

    public Object call(Object thiz, Object[] args) {
        if (!isAlive()) return null;
        Object[] safe = args == null ? new Object[0] : args;
        return QuickJsBridge.INSTANCE.callFunction(engine, pointer, safe);
    }

    /** 调对象上的某个方法（{@code obj.fn(...)} 的等价物）。 */
    public Object call(String name, Object[] args) {
        if (!isAlive()) return null;
        return QuickJsBridge.INSTANCE.callMethod(engine, pointer, name,
                args == null ? new Object[0] : args);
    }

    /**
     * 兼容混淆后的方法名（见 {@link QuickJSObject#a}）。
     * 有些 jar 把 quickjs 调用点 proguard 过，落到这个名字上。
     */
    public Object oOoOoOoOoOoOoO0o(Method method, Object thiz, Object[] args) throws Exception {
        if (method == null) return null;
        method.setAccessible(true);
        return method.invoke(thiz, args);
    }

    /** 属性是否存在（JSObject 里没有 hasOwnProperty 时用它兜底）。 */
    public boolean has(String name) {
        return getProperty(name) != null;
    }
}
