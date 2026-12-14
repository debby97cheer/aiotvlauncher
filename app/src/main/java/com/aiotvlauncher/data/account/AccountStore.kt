package com.aiotvlauncher.data.account

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.db.LibraryStore
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 账号体系：游客优先，可选切到「本人账号」。
 *
 * ## 参照 hongguoTV 的语义
 * - **游客直接可用**：不登录也能浏览、收藏、看进度；数据存本机
 * - **可选账号**：登录后把游客期间的记录并入该账号，之后各账号独立保存
 *
 * ## 这里的「账号」是什么
 * 红果的**手机号登录接口不在 openhongguo SDK 里**（它只做匿名设备），
 * 且产品上已决定不做红果登录，所以这里实现的是**本地账号**：
 * 一份独立的数据空间 + 一个名字。
 * 语义上与 hongguoTV 的「账号之间独立保存」一致，区别只是不需要联网校验。
 */
object AccountStore {

    private const val PREF = "nexttv_accounts"
    private const val K_PROFILES = "profiles_json"
    private const val K_ACTIVE = "active_id"
    private const val K_MIGRATED = "guest_migrated_"

    const val GUEST = "guest"

    data class Profile(val id: String, val name: String)

    /** 全部本地账号（不含游客）。 */
    var profiles by mutableStateOf<List<Profile>>(emptyList())
        private set

    /** 当前身份：`guest` 或某个 profile id。 */
    var activeId by mutableStateOf(GUEST)
        private set

    val isGuest: Boolean get() = activeId == GUEST

    val displayName: String
        get() = if (isGuest) "游客" else profiles.firstOrNull { it.id == activeId }?.name ?: "游客"

    @Volatile
    private var app: Context? = null

    fun init(context: Context) {
        app = context.applicationContext
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        profiles = runCatching {
            val raw = p.getString(K_PROFILES, null) ?: return@runCatching emptyList()
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id")
                if (id.isBlank()) null else Profile(id, o.optString("name").ifBlank { "账号" })
            }
        }.getOrElse { emptyList() }

        activeId = p.getString(K_ACTIVE, null)?.takeIf { it == GUEST || profiles.any { p2 -> p2.id == it } }
            ?: GUEST
        applyScope()
    }

    /** 新建并切换到一个本地账号。 */
    fun createProfile(context: Context, name: String): Profile {
        val profile = Profile("u" + UUID.randomUUID().toString().take(8), name.ifBlank { "我的账号" })
        profiles = profiles + profile
        activeId = profile.id
        applyScope()
        persist()
        return profile
    }

    fun renameProfile(context: Context, id: String, name: String) {
        profiles = profiles.map { if (it.id == id) it.copy(name = name.ifBlank { it.name }) else it }
        persist()
    }

    fun deleteProfile(context: Context, id: String) {
        profiles = profiles.filterNot { it.id == id }
        if (activeId == id) activeId = GUEST
        persist()
        applyScope()
    }

    /**
     * 切换身份。
     *
     * 第一次切入某个账号时，把游客期间的数据并入该账号——对应 hongguoTV 的
     * 「游客记录只自动并入首次登录的账号，账号之间独立保存」。
     */
    suspend fun switchTo(context: Context, id: String) {
        if (id != GUEST && profiles.none { it.id == id }) return
        activeId = id
        persist()
        applyScope()
        if (id != GUEST) mergeGuestInto(context, id)
    }

    private fun applyScope() {
        LibraryStore.userScope = activeId
    }

    /**
     * 把游客的数据搬到账号下（只搬一次）。
     *
     * 做法是把 itemId 的前缀从 `guest|` 换成 `uXXX|`。
     * 不用逐条重建实体，是因为收藏、进度、阅读进度都以 itemId 为主键，
     * 改前缀即可整体迁移，也不会丢字段。
     */
    private suspend fun mergeGuestInto(context: Context, profileId: String) {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        if (p.getBoolean(K_MIGRATED + profileId, false)) return
        runCatching { LibraryStore.migrateScope(GUEST, profileId) }
        p.edit().putBoolean(K_MIGRATED + profileId, true).apply()
    }

    private fun persist() {
        val ctx = app ?: return
        runCatching {
            val arr = JSONArray()
            profiles.forEach { pr ->
                arr.put(JSONObject().apply {
                    put("id", pr.id)
                    put("name", pr.name)
                })
            }
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(K_PROFILES, arr.toString())
                .putString(K_ACTIVE, activeId)
                .apply()
        }
    }
}
