package com.aiotvlauncher.data.ext

import java.util.zip.ZipFile

/**
 * 只读 dex 的**类名表**，不做任何编译/优化。
 *
 * ## 为什么要自己解析
 *
 * 扩展加载器原来的做法是：把 `classes.dex` 从 zip 里拷到 `files/extensions/scan.dex`，
 * 再 `DexFile.loadDex(src, odex, 0)` 拿 `entries()`。这一步会让 ART **真的去 dex2oat**：
 * 每个扩展一次，冷启动 4 个扩展就是 4 个 dex2oat 子进程；而 `scan.dex` 是同一个文件名
 * 被反复覆盖，ART 每次都对不上 checksum，于是**每次启动都重新编译**，缓存永远不命中。
 *
 * 实测（N1 / Android 9）冷启动日志：
 * ```
 * E Dex checksum does not match for dex: .../extensions/scan.dex.Expected: 3109652771, actual: 2579823588
 * I dex2oat : /system/bin/dex2oat --dex-file=.../extensions/scan.dex --compiler-filter=quicken
 * ```
 * 这段要占掉秒级的 CPU/IO，而它换来的信息只是「包里有哪几个类名」。
 *
 * dex 的头结构足够简单（string_ids / type_ids / class_defs 三张表 + 每项的偏移量），
 * 直接在内存里读一遍几十行就够，10–30 ms 搞定，且不产生任何中间文件。
 *
 * 只解析 `classes.dex`：扩展包都是单 dex；多 dex 的包按第一份处理，与旧行为一致。
 */
internal object DexIndex {

    private const val HEADER_SIZE = 0x70

    /**
     * 列出 [apk] 里 `classes.dex` 声明的所有类，返回 JVM 形式（`com.foo.Bar`）。
     *
     * 读不出来（不是 zip、没有 classes.dex、magic 不对）时返回空列表 —— 调用方
     * 本来就要"一堆类名逐个尝试"，空列表和旧实现抛异常的区别只是日志一行。
     */
    fun classNames(apk: java.io.File): List<String> {
        return runCatching {
            val out = ArrayList<String>()
            ZipFile(apk).use { zip ->
                // 扫描包内全部 dex（classes.dex、classes2.dex…），防止多 dex 扩展丢类
                val entries = zip.entries().asSequence()
                    .filter { !it.isDirectory && it.name.matches(Regex("""classes\d*\.dex""")) }
                    .sortedBy { it.name }
                    .toList()
                for (entry in entries) {
                    if (entry.size > 32L * 1024 * 1024) continue
                    val bytes = zip.getInputStream(entry).use { it.readBytes() }
                    out += parse(bytes)
                }
            }
            out
        }.getOrDefault(emptyList())
    }

    /** 直接解析一段 dex 字节（单测入口，也给"内存里已经有 dex"的场景用）。 */
    fun parse(bytes: ByteArray): List<String> {
        if (bytes.size < HEADER_SIZE) return emptyList()
        // magic: 'd' 'e' 'x' '\n' '0' '3' '5' '\0'（035/036/037/038/039 都一样）
        if (bytes[0] != 'd'.code.toByte() || bytes[1] != 'e'.code.toByte() ||
            bytes[2] != 'x'.code.toByte() || bytes[3] != '\n'.code.toByte()
        ) return emptyList()
        // endian_tag：小端 dex 是 0x12345678
        if (u4(bytes, 0x28) != 0x12345678L) return emptyList()

        val stringIdsSize = u4(bytes, 0x38).toInt()
        val stringIdsOff = u4(bytes, 0x3C).toInt()
        val typeIdsSize = u4(bytes, 0x40).toInt()
        val typeIdsOff = u4(bytes, 0x44).toInt()
        val classDefsSize = u4(bytes, 0x60).toInt()
        val classDefsOff = u4(bytes, 0x64).toInt()
        if (stringIdsSize <= 0 || typeIdsSize <= 0 || classDefsSize <= 0) return emptyList()
        if (!inRange(bytes, stringIdsOff, stringIdsSize * 4L)) return emptyList()
        if (!inRange(bytes, typeIdsOff, typeIdsSize * 4L)) return emptyList()
        if (!inRange(bytes, classDefsOff, classDefsSize * 32L)) return emptyList()

        val out = ArrayList<String>(classDefsSize)
        for (i in 0 until classDefsSize) {
            val classIdx = u4(bytes, classDefsOff + i * 32).toInt()
            if (classIdx < 0 || classIdx >= typeIdsSize) continue
            // type_id 里存的是 descriptor（"Lcom/foo/Bar;"）在 string_ids 里的下标
            val descriptorIdx = u4(bytes, typeIdsOff + classIdx * 4).toInt()
            if (descriptorIdx < 0 || descriptorIdx >= stringIdsSize) continue
            val dataOff = u4(bytes, stringIdsOff + descriptorIdx * 4).toInt()
            if (!inRange(bytes, dataOff, 1)) continue
            val raw = readString(bytes, dataOff) ?: continue
            toClassName(raw)?.let(out::add)
        }
        return out
    }

    /**
     * `Lcom/foo/Bar;` → `com.foo.Bar`。
     *
     * 数组/基本类型描述符（`[Lcom/foo/Bar;`、`I`）不是类定义，直接丢掉。
     */
    private fun toClassName(descriptor: String): String? {
        if (descriptor.length < 3) return null
        if (descriptor[0] != 'L' || descriptor[descriptor.length - 1] != ';') return null
        val inner = descriptor.substring(1, descriptor.length - 1)
        if (inner.isEmpty() || inner.indexOf('/') < 0) return null
        return inner.replace('/', '.')
    }

    /** string_data_item：uleb128 的 utf16 长度 + MUTF-8 正文（这里按 UTF-8 读，类名不含特殊字符）。 */
    private fun readString(bytes: ByteArray, offset: Int): String? {
        var pos = offset
        // 跳过 uleb128
        var shift = 0
        while (pos < bytes.size) {
            val b = bytes[pos].toInt() and 0xFF
            pos++
            if (b and 0x80 == 0) break
            shift += 7
            if (shift > 28) return null
        }
        val end = run {
            var i = pos
            while (i < bytes.size && bytes[i] != 0.toByte()) i++
            i
        }
        if (end <= pos) return null
        return runCatching { String(bytes, pos, end - pos, Charsets.UTF_8) }.getOrNull()
    }

    private fun u4(bytes: ByteArray, off: Int): Long {
        if (!inRange(bytes, off, 4)) return -1
        return (bytes[off].toLong() and 0xFF) or
            ((bytes[off + 1].toLong() and 0xFF) shl 8) or
            ((bytes[off + 2].toLong() and 0xFF) shl 16) or
            ((bytes[off + 3].toLong() and 0xFF) shl 24)
    }

    private fun inRange(bytes: ByteArray, off: Int, len: Long): Boolean =
        off >= 0 && len >= 0 && off.toLong() + len <= bytes.size
}
