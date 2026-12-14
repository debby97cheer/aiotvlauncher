package com.lagradost.cloudstream3.ui.settings.extensions

/** 扩展仓库条目。扩展侧只读 `url`。 */
data class RepositoryData(
    val name: String = "",
    val url: String = "",
    val iconUrl: String? = null,
    val description: String? = null,
    val isEnabled: Boolean = true,
)
