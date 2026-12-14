package com.lagradost.cloudstream3.metaproviders

import com.lagradost.cloudstream3.MainAPI

/**
 * 元数据提供方：扩展有时 `object MyProvider : TmdbProvider()` 来复用它的 TMDB 逻辑。
 * 这里只给出可实例化的骨架（不实现 TMDB 抓取，抓取由扩展自己完成）。
 */
open class TmdbProvider : MainAPI() {
    init {
        name = "TmdbProvider"
        mainUrl = "https://www.themoviedb.org"
        lang = "en"
    }
}

open class TraktProvider : MainAPI() {
    init {
        name = "TraktProvider"
        mainUrl = "https://trakt.tv"
        lang = "en"
    }
}
