package com.lagradost.cloudstream3

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking

/**
 * 并发集合工具。文件名叫 `ParCollections.kt` 是**硬要求**：
 * 扩展调用的是 `com.lagradost.cloudstream3.ParCollectionsKt.amap(...)`，
 * 顶层函数所在的 Kt 类名由文件名决定。
 *
 * 签名同样是硬要求：上游 `apmap` / `argamap` 是**非 suspend**（内部 runBlocking），
 * 字节码为 `apmap(List, Function2)List` 与 `argamap(Function1[])List`；
 * 写成 suspend 会多一个 Continuation 参数，扩展调用即 NoSuchMethodError。
 */

/** 并行 map（每个元素一个协程，全部完成后按原顺序返回）。 */
suspend fun <A, B> List<A>.amap(fn: suspend (A) -> B): List<B> = coroutineScope {
    map { item -> async { fn(item) } }.awaitAll()
}

suspend fun <A, B> List<A>.amapIndexed(fn: suspend (Int, A) -> B): List<B> = coroutineScope {
    mapIndexed { index, item -> async { fn(index, item) } }.awaitAll()
}

/** 把所有任务并发跑一遍，不关心返回值。 */
suspend fun runAllAsync(vararg functions: suspend () -> Unit) = coroutineScope {
    functions.forEach { fn -> async { fn() } }
}

/** 上游的老名字，和 [amap] 同一语义但**阻塞等待**（扩展按 `ParCollectionsKt.apmap` 找）。 */
fun <A, B> List<A>.apmap(fn: suspend (A) -> B): List<B> = runBlocking { amap(fn) }

/** 并发跑一组无参任务并收集返回值：同样非 suspend。 */
fun argamap(vararg functions: suspend () -> Unit): List<Any?> = runBlocking {
    functions.map { fn -> async { fn() } }.awaitAll()
}
