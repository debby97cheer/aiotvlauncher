package com.aiotvlauncher.data.drama

import android.content.Context
import com.aiotvlauncher.data.drama.hongguo.HgCredentialStore
import java.io.File

/**
 * 红果旧桥接占位适配器：
 * 原 `openhongguo:0.4.1`（含 2.8MB `libgojni.so`）已从主壳彻底剥离，
 * 红果短剧统一由独立功能插件 `official.hongguo` 提供。
 * 保留本类最小签名以兼容 [DramaHub] 与历史短剧接口契约。
 */
class OpenHongguoSource(private val context: Context) : DramaSource {

    override val label: String = "红果旧桥接（已迁移至红果插件）"

    private val credentialStore by lazy { HgCredentialStore(context.applicationContext) }

    fun credentials(): HgCredentialStore = credentialStore

    fun profileFile(): File =
        File(context.applicationContext.noBackupFilesDir, "openhongguo/anonymous.json")

    suspend fun clearCredential(): Result<Unit> = runCatching {
        credentialStore.clearAll()
        runCatching { profileFile().delete() }
        Unit
    }

    private fun migratedError(): Nothing = throw DramaException(
        "内置红果旧桥接已剥离以精简主壳体积，请前往「设置 → 界面与桌面 → 功能插件」安装「红果」插件，或切换至其他短剧源。",
    )

    override suspend fun test(): Result<String> =
        Result.failure(DramaException("内置红果旧桥接已迁移至独立「红果」功能插件"))

    override suspend fun channels(): List<DramaChannel> = migratedError()

    override suspend fun browse(channel: DramaChannel, page: Int, cursor: String?): DramaPage = migratedError()

    override suspend fun search(query: String, page: Int, filters: DramaFilters): DramaPage = migratedError()

    override suspend fun detail(seriesId: String): DramaSeries = migratedError()

    override suspend fun episodes(seriesId: String): List<DramaEpisode> = migratedError()

    override suspend fun resolve(episodeId: String): List<DramaStream> = migratedError()
}
