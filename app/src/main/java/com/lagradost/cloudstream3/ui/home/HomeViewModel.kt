package com.lagradost.cloudstream3.ui.home

import com.lagradost.cloudstream3.utils.DataStoreHelper

/**
 * 扩展里偶尔调 `HomeViewModel.getResumeWatching()` 读"继续观看"。
 * 我们自己的观看历史存在 Room 里、由影视页管理，所以这里返回空列表（明确"没有"，
 * 而不是给假数据）。
 */
class HomeViewModel {
    companion object {
        suspend fun getResumeWatching(): List<DataStoreHelper.ResumeWatchingResult> = emptyList()
    }
}
