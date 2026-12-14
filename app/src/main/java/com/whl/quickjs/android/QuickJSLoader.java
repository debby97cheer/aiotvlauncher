package com.whl.quickjs.android;

import com.whl.quickjs.wrapper.QuickJSContext;

/**
 * QuickJS 加载器（宿主兼容层）。
 *
 * <p>真实库里这个类负责 {@code System.loadLibrary("quickjs")} —— 也就是加载按 ABI 编译的 .so。
 * 我们不用原生库（见 {@code QuickJsBridge} 的说明），所以这些方法都是空操作：
 * jar 调它们只是为了「确保引擎可用」，而引擎已经在 {@code QuickJSContext.create()} 里备好了。
 *
 * <p>保留同名类与方法的意义：jar 里有 {@code QuickJSLoader.init()} 这类静态调用，
 * 类不存在就会在 {@code <clinit>} 阶段炸掉，连带整个 spider 类无法实例化。
 */
public class QuickJSLoader {

    /** 与真实库一致的 Console 接口（jar 里以 {@code QuickJSLoader$Console} 引用）。 */
    public interface Console {
        void log(String message);

        void info(String message);

        void warn(String message);

        void error(String message);
    }

    /** 空操作：无需加载原生库。 */
    public static void init() {
    }

    /** 空操作：某些分支会传 Context 预加载 so。 */
    public static void init(Object context) {
    }

    /** 空操作：原生库不在，绑定 console 也不会生效。 */
    public void initConsoleLog(QuickJSContext context) {
    }

    /**
     * 兼容混淆后的方法名。语义按「把 args 打到 console」实现，
     * 这样即使 jar 真走到这里，日志也不会丢。
     */
    public Object oOoOoOoOoOoOoO0o(Console console, Object[] args) {
        if (console == null) return null;
        StringBuilder sb = new StringBuilder();
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                if (i > 0) sb.append(' ');
                sb.append(args[i]);
            }
        }
        console.log(sb.toString());
        return null;
    }
}
