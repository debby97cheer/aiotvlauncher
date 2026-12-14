package com.nexttv.tv.data.spider;

import android.content.Context;

import java.util.HashMap;
import java.util.List;

/**
 * NextTV 的 Spider ABI 契约（方法名与签名对齐 CatVod / FongMi 的 Spider）。
 *
 * 真实 spider.jar 里的类并不需要 implements 这个接口——它们继承的是各自宿主的
 * com.github.catvod.crawler.Spider。加载器按方法名反射调用（duck typing），
 * 所以这里只是给「自己写一个 spider」提供一份可编译的契约，同时把 JSON 约定写清楚。
 *
 * 返回值全是 JSON 字符串，字段沿用苹果CMS 风格：
 *
 * <pre>
 * homeContent     {"class":[{"type_id":"1","type_name":"电影"}],
 *                  "list":[{"vod_id":"..","vod_name":"..","vod_pic":"..","vod_remarks":".."}]}
 * categoryContent {"list":[...], "page":1, "pagecount":9, "total":180}
 * searchContent   {"list":[...]}
 * detailContent   {"list":[{"vod_id":"..","vod_name":"..",
 *                           "vod_play_from":"线路A$$$线路B",
 *                           "vod_play_url":"第1集$url#第2集$url$$$第1集$url"}]}
 * playerContent   {"url":"http://..","header":{"Referer":".."},"parse":0}
 * </pre>
 */
public interface Spider {

    void init(Context context, String extend) throws Exception;

    String homeContent(boolean filter) throws Exception;

    String categoryContent(String tid, String pg, boolean filter,
                           HashMap<String, String> extend) throws Exception;

    String detailContent(List<String> ids) throws Exception;

    String searchContent(String key, boolean quick) throws Exception;

    String playerContent(String flag, String id, List<String> vipFlags) throws Exception;
}
