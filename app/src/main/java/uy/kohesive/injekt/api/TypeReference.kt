package uy.kohesive.injekt.api

import java.lang.reflect.Type

/**
 * 上游 Injekt 的 `TypeReference<T>`（本文件对应上游 `api/.../TypeInfo.kt`）。
 *
 * ## 为什么必须补
 *
 * `Injekt.get<T>()` / `injectLazy()` 是 **inline + reified**，编译期就被展开进扩展 dex：
 *
 * ```kotlin
 * val ref = object : FullTypeReference<Json>() {}   // fullType<T>()
 * Injekt.getInjekt().getInstance(ref.type)          // 静态类型是 TypeReference.getType()
 * ```
 *
 * 宿主此前只补了 `FullTypeReference`，没补它实现的这个接口。ART 在校验
 * 扩展里的匿名类 `…$fullType$1` 时要解析 `Luy/kohesive/injekt/api/TypeReference;`，
 * 于是 **还没发任何网络请求** 就直接：
 * ```
 * NoClassDefFoundError: Failed resolution of: Luy/kohesive/injekt/api/TypeReference;
 *   at …jable.d.invoke → SynchronizedLazyImpl.getValue → latestUpdatesParse
 * ```
 * 表现就是「Jable 搜索 0 条」，很容易被误判成站点挂了 / Cloudflare 拦了 / 解析规则过期。
 * 5.7.14 补 `Video` getter 是同一类问题：宿主 ABI 少一个类型，扩展在初始化阶段就死。
 *
 * 这里保持与上游一致的签名（`val type: Type`，编译成 `getType()`），
 * 让扩展 dex 里的 `invokeinterface TypeReference.getType()` 能直接命中。
 */
interface TypeReference<T> {
    val type: Type
}
