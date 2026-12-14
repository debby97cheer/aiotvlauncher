package com.lagradost.cloudstream3.utils

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 上游 `APIHolder.apis` / `allProviders` 用的线程安全列表类型。
 * 扩展一般只读（`size`、`forEach`），所以这里用 CopyOnWriteArrayList 代理即可。
 */
open class AtomicList<T>(items: Collection<T> = emptyList()) :
    MutableList<T> by CopyOnWriteArrayList(items)

open class AtomicMutableList<T>(items: Collection<T> = emptyList()) : AtomicList<T>(items)
