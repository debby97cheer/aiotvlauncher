package uy.kohesive.injekt

import uy.kohesive.injekt.api.InjektScope

/**
 * 文件必须叫 Injekt.kt —— Kotlin 会把顶层函数编译到 `InjektKt` 类，
 * 而扩展字节码里写的正是 `Luy/kohesive/injekt/InjektKt;.getInjekt()`。
 */
fun getInjekt(): InjektScope = InjektScope.shared
