package uy.kohesive.injekt.api

import java.lang.reflect.Type

/**
 * Injekt（Aniyomi 用的轻量 DI 库）的最小实现。
 *
 * 为什么需要：很多 Aniyomi 扩展的 `preferences` / `client` 是这么写的
 *
 * ```kotlin
 * private val preferences by lazy { Injekt.get<SharedPreferences>() }
 * ```
 *
 * 它们编译后（inline 展开）直接引用 `InjektKt.getInjekt()` →
 * `InjektScope.getInstance(Type)`，宿主不给这几行就会
 * `NoClassDefFoundError: uy/kohesive/injekt/InjektKt`。
 *
 * 我们不做真正的 DI：只按「类型 → 现成实例」查表，查不到再尝试无参构造。
 */

/** 对应上游 `FullTypeReference`：把 Kotlin 的 KClass/Type 包一层。 */
/**
 * 关键点：扩展里的 `Injekt.get<T>()` 是 **inline + reified**，编译后会被展开成
 *
 * ```kotlin
 * new FullTypeReference<T>() {}.type   // 匿名子类，无参构造、无字段
 * ```
 *
 * 也就是说类型信息**不在构造参数里**，而是藏在匿名子类的泛型签名
 * （`FullTypeReference<Application>`）上。所以这里必须是泛型 open 类，
 * 用 `genericSuperclass` 反推实际类型参数：
 *  - 声明成非泛型 → 拿不到类型（上次就被传了 null，NPE）；
 *  - 声明成 final → 类加载直接 VerifyError。
 */
open class FullTypeReference<T> : TypeReference<T> {
    /** 与上游一致：非空的 [java.lang.reflect.Type]（签名是 `getType()`）。 */
    override val type: Type
        get() {
            val sup = javaClass.genericSuperclass
            if (sup is java.lang.reflect.ParameterizedType) {
                return sup.actualTypeArguments.firstOrNull() ?: fallbackType()
            }
            // 泛型信息被剥离时，退回父类（至少不是 null，交给注册表按可赋值性匹配）
            return fallbackType()
        }

    private fun fallbackType(): Type = javaClass.superclass ?: javaClass
}

interface InjektFactory {
    /** 参数可为 null：扩展在泛型信息缺失时会传 null，我们要返回 null 而不是抛 NPE。 */
    fun getInstance(type: Type?): Any?
}

/**
 * 上游 `InjektScope` 本身就是一个 [InjektFactory]：扩展里会把 `getInjekt()` 的返回值
 * **强转成 InjektFactory** 再调 `getInstance(Type)`。不实现这个接口就是 ClassCastException。
 */
open class InjektScope : InjektFactory {

    /** 注册表：类型 → 实例（可重复注册，后注册覆盖先注册）。 */
    private val registry = LinkedHashMap<Type, Any>()

    fun <T : Any> register(type: Class<T>, value: T) {
        registry[type] = value
    }

    fun registerType(type: Type, value: Any) {
        registry[type] = value
    }

    /** 扩展实际调用的入口。 */
    override fun getInstance(type: Type?): Any? {
        if (type == null) return null
        registry[type]?.let { return it }
        val clazz = type as? Class<*> ?: return null
        // 有些扩展要的是父类/接口（如 Context）。按可赋值性兜一层。
        registry.entries.firstOrNull { (k, _) -> (k as? Class<*>)?.isAssignableFrom(clazz) == true }
            ?.let { return it.value }
        registry.entries.firstOrNull { (k, _) -> (k as? Class<*>)?.let { clazz.isAssignableFrom(it) } == true }
            ?.let { return it.value }
        // 最后尝试无参构造（部分扩展 get 的是自己的工具单例）
        return runCatching {
            clazz.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        }.getOrNull()
    }

    fun clear() = registry.clear()

    companion object {
        /** 全局唯一作用域，`InjektKt.getInjekt()` 就返回它。 */
        val shared: InjektScope by lazy { InjektScope() }
    }
}
