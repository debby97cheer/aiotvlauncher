package com.whl.quickjs.wrapper;

import com.aiotvlauncher.data.js.QuickJsBridge;

/** JS 数组引用。下标读写走句柄，改的是数组本体。 */
public class JSArray extends JSObject {

    public JSArray(QuickJSContext context, long engine, long pointer) {
        super(context, engine, pointer);
    }

    public int length() {
        if (!isAlive()) return 0;
        return QuickJsBridge.INSTANCE.length(engine, pointer);
    }

    public Object get(int index) {
        if (!isAlive()) return null;
        return QuickJsBridge.INSTANCE.getIndex(engine, pointer, index);
    }

    public void set(int index, Object value) {
        if (!isAlive()) return;
        QuickJsBridge.INSTANCE.setIndex(engine, pointer, index, value);
    }

    public void push(Object value) {
        set(length(), value);
    }
}
