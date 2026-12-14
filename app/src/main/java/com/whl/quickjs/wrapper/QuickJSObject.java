package com.whl.quickjs.wrapper;

import java.lang.reflect.Method;

/**
 * 旧版 quickjs-android 的中间基类（{@code JSObject} 曾直接继承它）。
 *
 * <p>有些 jar 是按老版本 SDK 编译的，方法调用点解析到 {@code QuickJSObject} 上。
 * 保留这个类并让 {@code JSObject} 继承它，两套 ABI 都能对上。
 *
 * <p>{@code a(Method, Object, Object[])} 是被混淆过的名字 —— 打包方用 proguard 处理过
 * 自己的 quickjs 引用，调用点的名字就是乱的。签名对上即可，语义按「反射调用」实现。
 */
public class QuickJSObject extends JSValue {

    protected QuickJSObject(QuickJSContext context, long engine, long pointer) {
        super(context, engine, pointer);
    }

    /** 兼容旧版混淆后的方法名：把 method 作用在 thiz 上。 */
    public Object a(Method method, Object thiz, Object[] args) throws Exception {
        if (method == null) return null;
        method.setAccessible(true);
        return method.invoke(thiz, args);
    }

    public Object getProperty(String name) {
        if (!isAlive()) return null;
        return com.aiotvlauncher.data.js.QuickJsBridge.INSTANCE
                .getProperty(engine, pointer, name);
    }

    public void setProperty(String name, Object value) {
        if (!isAlive()) return;
        com.aiotvlauncher.data.js.QuickJsBridge.INSTANCE
                .setProperty(engine, pointer, name, value);
    }
}
