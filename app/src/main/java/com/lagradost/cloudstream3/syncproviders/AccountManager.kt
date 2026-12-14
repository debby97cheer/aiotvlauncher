package com.lagradost.cloudstream3.syncproviders

import com.lagradost.cloudstream3.syncproviders.providers.AniListApi

/**
 * `AccountManager.getAniListApi()`。
 *
 * 必须是 **class + companion**：描述符是 `AccountManager$Companion.getAniListApi()`。
 */
class AccountManager {
    companion object {
        fun getAniListApi(): AniListApi = AniListApi
    }
}
