package com.github.catvod.crawler;

import android.util.Log;

/**
 * CatVod 的日志门面。spider.jar 里到处是 `SpiderDebug.log("...")`，
 * 缺这个类同样会让整个 jar 的类链接失败。
 */
public class SpiderDebug {

    private static final String TAG = "SpiderJar";

    public static void log(String msg) {
        Log.d(TAG, String.valueOf(msg));
    }

    public static void log(Throwable t) {
        Log.w(TAG, "spider 抛异常", t);
    }
}
