package com.aiotvlauncher.data.store

import android.content.Context
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.aiotvlauncher.data.diag.LogFacade as Log
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeUnit

/**
 * 商店与扫码传 APK 的三级静默安装管理器：
 * 1. **Root (`su`) 静默安装**（已 Root 的电视盒子/平板直接通过 `su -c pm install -r` 安装，零系统弹窗）；
 * 2. **本地 ADB (`127.0.0.1:5555`) 静默安装**（无需连接电脑，直连本机 `adbd` 执行流式安装）；
 * 3. **系统 `PackageInstaller` / `FileProvider` 兜底**（无 Root 且未开网络调试时无缝回退系统安装器）。
 */
object SilentApkInstaller {

    private const val TAG = "SilentApkInstaller"
    private const val PREF = "store_installer_prefs"
    private const val K_MODE = "install_mode"
    private const val K_ADB_PORT = "adb_port"

    enum class InstallMode(val label: String, val shortLabel: String, val desc: String) {
        AUTO(
            "自动静默（Root → 本地 ADB → 系统安装器）",
            "自动静默",
            "优先免弹窗静默安装（先 Root，再本机 ADB 127.0.0.1:5555），都不可用时自动退回系统安装器",
        ),
        LOCAL_ADB(
            "仅本地 ADB（127.0.0.1:5555，免电脑）",
            "本地ADB",
            "不弹系统安装器；需在电视开发者选项开启网络 ADB 调试（首次连接在电视确认一次授权即可）",
        ),
        ROOT(
            "仅 Root 静默安装（su）",
            "仅Root",
            "适合已 Root 盒子（如 N1），直接通过 su 调用 pm install 静默覆盖安装",
        ),
        SYSTEM(
            "仅系统安装器（标准模式）",
            "系统安装器",
            "始终使用 Android 原生 PackageInstaller / 系统安装界面",
        ),
    }

    data class SilentOutcome(
        val succeeded: Boolean,
        val viaLabel: String = "",
        val error: String = "",
        val allowSystemFallback: Boolean = true,
    )

    @Volatile private var initialized = false
    var mode by mutableStateOf(InstallMode.AUTO)
        private set
    var adbPort by mutableIntStateOf(5555)
        private set

    fun init(context: Context) {
        if (initialized) return
        val prefs = context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val saved = prefs.getString(K_MODE, null)
        mode = InstallMode.entries.firstOrNull { it.name == saved } ?: InstallMode.AUTO
        adbPort = prefs.getInt(K_ADB_PORT, 5555).coerceIn(1024, 65535)
        initialized = true
    }

    fun setMode(context: Context, next: InstallMode) {
        mode = next
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putString(K_MODE, next.name).apply()
    }

    fun isRootAvailable(): Boolean {
        return runCatching {
            val p = ProcessBuilder("su", "-c", "id")
                .redirectErrorStream(true)
                .start()
            val finished = waitForCompat(p, 2_500L)
            if (!finished) {
                destroyCompat(p)
                return@runCatching false
            }
            val out = p.inputStream.bufferedReader().readText()
            p.exitValue() == 0 && out.contains("uid=0")
        }.getOrDefault(false)
    }

    /** 尝试通过 Root 或本机 ADB 静默安装 APK。 */
    fun trySilentInstall(
        context: Context,
        apkFile: File,
        onStatus: (String) -> Unit = {},
    ): SilentOutcome {
        init(context)
        val cur = mode
        if (cur == InstallMode.SYSTEM) {
            return SilentOutcome(succeeded = false, allowSystemFallback = true)
        }

        val errors = mutableListOf<String>()

        // 1) Root (su)
        if (cur == InstallMode.AUTO || cur == InstallMode.ROOT) {
            onStatus("正在尝试 Root 静默安装…")
            val rootRes = installViaRoot(apkFile)
            if (rootRes.isSuccess) {
                return SilentOutcome(succeeded = true, viaLabel = "Root 静默安装")
            }
            val err = rootRes.exceptionOrNull()?.message.orEmpty()
            if (err.isNotBlank()) errors += "Root：$err"
            if (cur == InstallMode.ROOT) {
                return SilentOutcome(
                    succeeded = false,
                    error = "Root 静默安装失败：${err.ifBlank { "未获取到 su 权限" }}",
                    allowSystemFallback = false,
                )
            }
        }

        // 2) 本地 ADB (127.0.0.1:5555)
        if (cur == InstallMode.AUTO || cur == InstallMode.LOCAL_ADB) {
            onStatus("正在连接本地 ADB (127.0.0.1:$adbPort)…")
            val adbRes = LocalAdbClient.installApk(context, apkFile, port = adbPort, onStatus = onStatus)
            if (adbRes.isSuccess) {
                return SilentOutcome(succeeded = true, viaLabel = "本地 ADB 静默安装")
            }
            val err = adbRes.exceptionOrNull()?.message.orEmpty()
            if (err.isNotBlank()) errors += "本地ADB：$err"
            if (cur == InstallMode.LOCAL_ADB) {
                return SilentOutcome(
                    succeeded = false,
                    error = "本地 ADB 安装失败：${err.ifBlank { "请先开启网络 ADB 调试（端口 $adbPort）" }}",
                    allowSystemFallback = false,
                )
            }
        }

        Log.i(TAG, "静默安装未命中，回退系统安装器：${errors.joinToString(" | ")}")
        return SilentOutcome(
            succeeded = false,
            error = errors.joinToString("；"),
            allowSystemFallback = true,
        )
    }

    private fun installViaRoot(apkFile: File): Result<String> = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            // 流式 stdin 写入，避开 SELinux 拦截 pm 读取应用私有 cacheDir
            val streamOut = runSuStreamInstall(apkFile, "cmd package install -r -d -S ${apkFile.length()}")
            if (streamOut.contains("Success", ignoreCase = true)) return@runCatching streamOut.trim()
            val retryOut = runSuStreamInstall(apkFile, "pm install -r -S ${apkFile.length()}")
            if (retryOut.contains("Success", ignoreCase = true)) return@runCatching retryOut.trim()
            val tmpOut = runSuCopyInstall(apkFile)
            if (tmpOut.contains("Success", ignoreCase = true)) return@runCatching tmpOut.trim()
            error(tmpOut.ifBlank { retryOut.ifBlank { streamOut.ifBlank { "su 安装未返回 Success" } } })
        } else {
            val out = runSuCopyInstall(apkFile)
            if (out.contains("Success", ignoreCase = true)) return@runCatching out.trim()
            error(out.ifBlank { "su 安装失败" })
        }
    }

    private fun runSuStreamInstall(apkFile: File, pmCmd: String): String {
        val p = ProcessBuilder("su", "-c", pmCmd)
            .redirectErrorStream(true)
            .start()
        return try {
            FileInputStream(apkFile).use { fis ->
                p.outputStream.use { os ->
                    fis.copyTo(os, 64 * 1024)
                    os.flush()
                }
            }
            val finished = waitForCompat(p, 90_000L)
            if (!finished) {
                destroyCompat(p)
                return "su 执行超时"
            }
            p.inputStream.bufferedReader().readText()
        } catch (e: Throwable) {
            runCatching { destroyCompat(p) }
            e.message ?: "su 写入失败"
        }
    }

    private fun runSuCopyInstall(apkFile: File): String {
        val tmp = "/data/local/tmp/nexttv_root_${System.currentTimeMillis()}.apk"
        val src = apkFile.absolutePath.replace("\"", "\\\"")
        val script = "cp \"$src\" \"$tmp\" && chmod 644 \"$tmp\" && pm install -r \"$tmp\"; RET=\$?; rm -f \"$tmp\"; exit \$RET"
        val p = ProcessBuilder("su", "-c", script)
            .redirectErrorStream(true)
            .start()
        val finished = waitForCompat(p, 90_000L)
        if (!finished) {
            destroyCompat(p)
            return "su 安装超时"
        }
        return p.inputStream.bufferedReader().readText()
    }

    private fun waitForCompat(p: Process, timeoutMs: Long): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                p.exitValue()
                return true
            } catch (_: IllegalThreadStateException) {
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    return false
                }
            }
        }
        return false
    }

    private fun destroyCompat(p: Process) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            p.destroyForcibly()
        } else {
            p.destroy()
        }
    }
}
