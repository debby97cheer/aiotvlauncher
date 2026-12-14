package com.aiotvlauncher.data.store

import android.content.Context
import android.os.Build
import android.util.Base64
import com.aiotvlauncher.data.diag.LogFacade as Log
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher

/**
 * 纯 Kotlin 实现的本机 ADB TCP 客户端（默认连 `127.0.0.1:5555`）。
 *
 * 无需连接电脑、无需额外第三方库，直接按标准 ADB 线协议（CNXN / AUTH / OPEN / WRTE / OKAY / CLSE）
 * 与设备本机 `adbd` 通信执行 `cmd package install -r -S`（API 24+ 流式安装）或 `sync:` + `pm install`（API 21-23）。
 *
 * - 在已开启网络调试的盒子（如 N1 SlimBOX `ro.adb.secure=0`）上可直接零弹窗静默安装；
 * - 在开启 `ro.adb.secure=1` 的设备上，首次连接会发送本机生成的 2048-bit RSA 公钥，
 *   用户在电视弹出的「允许 USB 调试」框中勾选「始终允许」一次，之后即可持续免电脑静默安装。
 */
object LocalAdbClient {

    private const val TAG = "LocalAdbClient"

    private const val A_SYNC = 0x434e5953
    private const val A_CNXN = 0x4e584e43
    private const val A_OPEN = 0x4e45504f
    private const val A_OKAY = 0x59414b4f
    private const val A_CLSE = 0x45534c43
    private const val A_WRTE = 0x45545257
    private const val A_AUTH = 0x48545541

    private const val ADB_VERSION = 0x01000000
    private const val LOCAL_MAX_DATA = 64 * 1024

    private const val AUTH_TOKEN = 1
    private const val AUTH_SIGNATURE = 2
    private const val AUTH_RSAPUBLICKEY = 3

    /** SHA-1 DigestInfo ASN.1 DER 前缀（RFC 3447 §9.2），供 adbd `rsa_verify` 校验 20 字节 AUTH token。 */
    private val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
        0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
        0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
    )

    private data class AdbPacket(
        val cmd: Int,
        val arg0: Int,
        val arg1: Int,
        val data: ByteArray,
    )

    private data class KeyBundle(
        val privateKey: PrivateKey,
        val adbPublicKeyBytes: ByteArray,
    )

    data class ProbeResult(
        val reachable: Boolean,
        val authorized: Boolean,
        val message: String,
    )

    /** 探测本机 `127.0.0.1:<port>` 是否已开启网络 ADB 且完成 RSA 授权。 */
    fun probe(
        context: Context,
        host: String = "127.0.0.1",
        port: Int = 5555,
        allowPrompt: Boolean = false,
        onStatus: (String) -> Unit = {},
    ): ProbeResult {
        return try {
            connect(context, host, port, allowPrompt = allowPrompt, onStatus = onStatus).use {
                ProbeResult(
                    reachable = true,
                    authorized = true,
                    message = "本地 ADB ($host:$port) 已就绪",
                )
            }
        } catch (e: UnauthorizedAdbException) {
            ProbeResult(
                reachable = true,
                authorized = false,
                message = e.message ?: "本地 ADB 端口已开，等待授权",
            )
        } catch (e: Throwable) {
            ProbeResult(
                reachable = false,
                authorized = false,
                message = "未检测到本地 ADB ($host:$port)：${e.message ?: "请先开启网络 ADB 调试"}",
            )
        }
    }

    /** 通过本机 ADB 静默安装 APK。成功返回 `Result.success(输出文本)`。 */
    fun installApk(
        context: Context,
        apkFile: File,
        host: String = "127.0.0.1",
        port: Int = 5555,
        onStatus: (String) -> Unit = {},
    ): Result<String> = runCatching {
        require(apkFile.isFile && apkFile.length() > 0L) { "APK 文件不存在或为空" }
        connect(context, host, port, allowPrompt = true, onStatus = onStatus).use { session ->
            onStatus("正在通过本地 ADB 写入安装包…")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val out = session.execStreamInstall(apkFile, "exec:cmd package install -r -d -S ${apkFile.length()}")
                    .ifBlank { session.execStreamInstall(apkFile, "exec:pm install -r -d -S ${apkFile.length()}") }
                if (out.contains("Success", ignoreCase = true)) {
                    return@runCatching out.trim()
                }
                // 部分定制固件不支持 `-d` 降级参数或 `exec:`，退回到不带 `-d` 或 sync+shell
                val retry = session.execStreamInstall(apkFile, "exec:cmd package install -r -S ${apkFile.length()}")
                if (retry.contains("Success", ignoreCase = true)) {
                    return@runCatching retry.trim()
                }
                val syncOut = session.syncAndShellInstall(apkFile, onStatus)
                if (syncOut.contains("Success", ignoreCase = true)) {
                    return@runCatching syncOut.trim()
                }
                error(syncOut.ifBlank { retry.ifBlank { out.ifBlank { "ADB 安装未返回 Success" } } })
            } else {
                val out = session.syncAndShellInstall(apkFile, onStatus)
                if (out.contains("Success", ignoreCase = true)) {
                    return@runCatching out.trim()
                }
                error(out.ifBlank { "ADB 安装失败" })
            }
        }
    }

    private class UnauthorizedAdbException(msg: String) : IOException(msg)

    private class AdbSession(
        private val socket: Socket,
        private val input: DataInputStream,
        private val output: OutputStream,
        private val peerMaxData: Int,
    ) : AutoCloseable {

        private var nextLocalId = 1

        fun execStreamInstall(apkFile: File, service: String): String {
            val localId = nextLocalId++
            writePacket(output, A_OPEN, localId, 0, (service + "\u0000").toByteArray(Charsets.UTF_8))

            val remoteId = awaitOpenOkay(localId) ?: return ""
            val chunkSize = peerMaxData.coerceIn(4096, LOCAL_MAX_DATA)
            val buf = ByteArray(chunkSize)
            val resultOut = ByteArrayOutputStream()

            FileInputStream(apkFile).use { fis ->
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    val chunk = if (n == buf.size) buf else buf.copyOf(n)
                    writePacket(output, A_WRTE, localId, remoteId, chunk)
                    if (!awaitOkayOrCollect(localId, remoteId, resultOut)) break
                }
            }

            // 读取安装结果直到对端 CLSE（超时保护 60s）
            socket.soTimeout = 60_000
            while (true) {
                val pkt = runCatching { readPacket(input) }.getOrNull() ?: break
                when (pkt.cmd) {
                    A_WRTE -> {
                        if (pkt.arg1 == localId) {
                            resultOut.write(pkt.data)
                            writePacket(output, A_OKAY, localId, pkt.arg0, ByteArray(0))
                        }
                    }
                    A_CLSE -> {
                        if (pkt.arg1 == localId || pkt.arg0 == remoteId) {
                            writePacket(output, A_CLSE, localId, pkt.arg0, ByteArray(0))
                            break
                        }
                    }
                    A_OKAY -> Unit
                }
            }
            return resultOut.toString("UTF-8")
        }

        fun syncAndShellInstall(apkFile: File, onStatus: (String) -> Unit): String {
            val remotePath = "/data/local/tmp/nexttv_store_${System.currentTimeMillis()}.apk"
            onStatus("正在通过本地 ADB 推送安装包…")
            pushFile(apkFile, remotePath)
            onStatus("正在通过本地 ADB 执行安装…")
            val cmd = "pm install -r \"$remotePath\" ; rm -f \"$remotePath\""
            return runShell(cmd)
        }

        private fun pushFile(apkFile: File, remotePath: String) {
            val localId = nextLocalId++
            writePacket(output, A_OPEN, localId, 0, "sync:\u0000".toByteArray(Charsets.UTF_8))
            val remoteId = awaitOpenOkay(localId) ?: throw IOException("无法打开 ADB sync 通道")

            val modeSpec = "$remotePath,33188".toByteArray(Charsets.UTF_8) // 0100644
            val sendHdr = ByteBuffer.allocate(8 + modeSpec.size).order(ByteOrder.LITTLE_ENDIAN)
                .put("SEND".toByteArray(Charsets.US_ASCII))
                .putInt(modeSpec.size)
                .put(modeSpec)
                .array()
            val outSink = ByteArrayOutputStream()
            writeStreamChunks(localId, remoteId, sendHdr, outSink)

            val dataChunkMax = minOf(64 * 1024, peerMaxData.coerceAtLeast(4096) - 8).coerceAtLeast(1024)
            val readBuf = ByteArray(dataChunkMax)
            FileInputStream(apkFile).use { fis ->
                while (true) {
                    val n = fis.read(readBuf)
                    if (n <= 0) break
                    val frame = ByteBuffer.allocate(8 + n).order(ByteOrder.LITTLE_ENDIAN)
                        .put("DATA".toByteArray(Charsets.US_ASCII))
                        .putInt(n)
                        .put(readBuf, 0, n)
                        .array()
                    writeStreamChunks(localId, remoteId, frame, outSink)
                }
            }

            val doneFrame = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .put("DONE".toByteArray(Charsets.US_ASCII))
                .putInt((apkFile.lastModified() / 1000L).toInt())
                .array()
            writeStreamChunks(localId, remoteId, doneFrame, outSink)

            // 等待 OKAY 或 FAIL sync 回复
            socket.soTimeout = 15_000
            while (outSink.size() < 4) {
                val pkt = readPacket(input)
                if (pkt.cmd == A_WRTE && pkt.arg1 == localId) {
                    outSink.write(pkt.data)
                    writePacket(output, A_OKAY, localId, pkt.arg0, ByteArray(0))
                } else if (pkt.cmd == A_CLSE) {
                    break
                }
            }
            val quitFrame = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .put("QUIT".toByteArray(Charsets.US_ASCII))
                .putInt(0)
                .array()
            runCatching { writePacket(output, A_WRTE, localId, remoteId, quitFrame) }
            runCatching { writePacket(output, A_CLSE, localId, remoteId, ByteArray(0)) }

            val reply = outSink.toByteArray()
            if (reply.size >= 4 && String(reply, 0, 4, Charsets.US_ASCII) == "FAIL") {
                val msg = if (reply.size > 8) String(reply, 8, reply.size - 8, Charsets.UTF_8) else "sync FAIL"
                throw IOException("ADB 推送失败：$msg")
            }
        }

        private fun writeStreamChunks(localId: Int, remoteId: Int, payload: ByteArray, sink: ByteArrayOutputStream) {
            val max = peerMaxData.coerceIn(1024, LOCAL_MAX_DATA)
            var offset = 0
            while (offset < payload.size) {
                val len = minOf(max, payload.size - offset)
                val slice = payload.copyOfRange(offset, offset + len)
                writePacket(output, A_WRTE, localId, remoteId, slice)
                if (!awaitOkayOrCollect(localId, remoteId, sink)) {
                    throw IOException("ADB 通道在对端提前关闭")
                }
                offset += len
            }
        }

        fun runShell(command: String): String {
            val localId = nextLocalId++
            writePacket(output, A_OPEN, localId, 0, "shell:$command\u0000".toByteArray(Charsets.UTF_8))
            val remoteId = awaitOpenOkay(localId) ?: return ""
            val out = ByteArrayOutputStream()
            socket.soTimeout = 60_000
            while (true) {
                val pkt = runCatching { readPacket(input) }.getOrNull() ?: break
                when (pkt.cmd) {
                    A_WRTE -> {
                        if (pkt.arg1 == localId) {
                            out.write(pkt.data)
                            writePacket(output, A_OKAY, localId, pkt.arg0, ByteArray(0))
                        }
                    }
                    A_CLSE -> {
                        if (pkt.arg1 == localId || pkt.arg0 == remoteId) {
                            writePacket(output, A_CLSE, localId, pkt.arg0, ByteArray(0))
                            break
                        }
                    }
                }
            }
            return out.toString("UTF-8")
        }

        private fun awaitOpenOkay(localId: Int): Int? {
            socket.soTimeout = 10_000
            while (true) {
                val pkt = readPacket(input)
                when (pkt.cmd) {
                    A_OKAY -> if (pkt.arg1 == localId) return pkt.arg0
                    A_CLSE -> if (pkt.arg1 == localId) return null
                    A_WRTE -> {
                        if (pkt.arg1 == localId) {
                            writePacket(output, A_OKAY, localId, pkt.arg0, ByteArray(0))
                        }
                    }
                }
            }
        }

        private fun awaitOkayOrCollect(localId: Int, remoteId: Int, sink: ByteArrayOutputStream): Boolean {
            socket.soTimeout = 20_000
            while (true) {
                val pkt = readPacket(input)
                when (pkt.cmd) {
                    A_OKAY -> if (pkt.arg1 == localId) return true
                    A_WRTE -> {
                        if (pkt.arg1 == localId) {
                            sink.write(pkt.data)
                            writePacket(output, A_OKAY, localId, pkt.arg0, ByteArray(0))
                        }
                    }
                    A_CLSE -> {
                        if (pkt.arg1 == localId || pkt.arg0 == remoteId) {
                            runCatching { writePacket(output, A_CLSE, localId, pkt.arg0, ByteArray(0)) }
                            return false
                        }
                    }
                }
            }
        }

        override fun close() {
            runCatching { socket.close() }
        }
    }

    private fun connect(
        context: Context,
        host: String,
        port: Int,
        allowPrompt: Boolean,
        onStatus: (String) -> Unit,
    ): AdbSession {
        val socket = Socket()
        socket.connect(InetSocketAddress(host, port), 2_000)
        socket.soTimeout = 6_000
        val input = DataInputStream(socket.getInputStream())
        val output = socket.getOutputStream()

        try {
            val banner = "host::features=shell_v2,cmd\u0000".toByteArray(Charsets.UTF_8)
            writePacket(output, A_CNXN, ADB_VERSION, LOCAL_MAX_DATA, banner)

            var triedSignature = false
            var sentPubKey = false
            var keys: KeyBundle? = null

            while (true) {
                val pkt = readPacket(input)
                when (pkt.cmd) {
                    A_CNXN -> {
                        val peerMax = pkt.arg1.coerceIn(4096, 1024 * 1024)
                        return AdbSession(socket, input, output, peerMax)
                    }
                    A_AUTH -> {
                        if (pkt.arg0 != AUTH_TOKEN) {
                            throw IOException("未知 ADB AUTH 类型：${pkt.arg0}")
                        }
                        val k = keys ?: loadOrCreateKey(context).also { keys = it }
                        if (!triedSignature) {
                            triedSignature = true
                            val sig = signAdbToken(pkt.data, k.privateKey)
                            writePacket(output, A_AUTH, AUTH_SIGNATURE, 0, sig)
                        } else if (!sentPubKey) {
                            if (!allowPrompt) {
                                throw UnauthorizedAdbException("本地 ADB 需要首次授权，请点击「检测/预授权本地 ADB」并在电视弹窗确认")
                            }
                            sentPubKey = true
                            onStatus("请在电视弹出的调试授权窗中勾选「始终允许」并按确认…")
                            socket.soTimeout = 30_000
                            writePacket(output, A_AUTH, AUTH_RSAPUBLICKEY, 0, k.adbPublicKeyBytes)
                        } else {
                            throw UnauthorizedAdbException("本地 ADB 授权被拒绝或超时")
                        }
                    }
                    else -> {
                        Log.w(TAG, "握手收到非预期包 cmd=0x${pkt.cmd.toString(16)}")
                    }
                }
            }
        } catch (e: Throwable) {
            runCatching { socket.close() }
            throw e
        }
    }

    private fun writePacket(out: OutputStream, cmd: Int, arg0: Int, arg1: Int, data: ByteArray) {
        var checksum = 0
        for (b in data) checksum += (b.toInt() and 0xFF)
        val hdr = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cmd)
            .putInt(arg0)
            .putInt(arg1)
            .putInt(data.size)
            .putInt(checksum)
            .putInt(cmd xor -1)
            .array()
        out.write(hdr)
        if (data.isNotEmpty()) out.write(data)
        out.flush()
    }

    private fun readPacket(ins: DataInputStream): AdbPacket {
        val hdr = ByteArray(24)
        ins.readFully(hdr)
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = bb.int
        val arg0 = bb.int
        val arg1 = bb.int
        val len = bb.int
        bb.int // checksum
        val magic = bb.int
        if (magic != (cmd xor -1)) {
            throw IOException("ADB 包魔数校验失败")
        }
        if (len < 0 || len > 4 * 1024 * 1024) {
            throw IOException("ADB 包长度异常：$len")
        }
        val data = if (len > 0) ByteArray(len).also { ins.readFully(it) } else ByteArray(0)
        return AdbPacket(cmd, arg0, arg1, data)
    }

    private fun loadOrCreateKey(context: Context): KeyBundle {
        val dir = File(context.applicationContext.filesDir, "adb").apply { mkdirs() }
        val privFile = File(dir, "adbkey.pk8")
        val pubFile = File(dir, "adbkey.x509")
        val kf = KeyFactory.getInstance("RSA")
        if (privFile.isFile && pubFile.isFile) {
            runCatching {
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privFile.readBytes()))
                val pub = kf.generatePublic(X509EncodedKeySpec(pubFile.readBytes())) as RSAPublicKey
                val adbPub = (encodeAndroidRsaPublicKey(pub) + "\u0000").toByteArray(Charsets.UTF_8)
                return KeyBundle(priv, adbPub)
            }
        }
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()
        val pub = kp.public as RSAPublicKey
        privFile.writeBytes(kp.private.encoded)
        pubFile.writeBytes(pub.encoded)
        val adbPub = (encodeAndroidRsaPublicKey(pub) + "\u0000").toByteArray(Charsets.UTF_8)
        return KeyBundle(kp.private, adbPub)
    }

    private fun signAdbToken(token: ByteArray, privateKey: PrivateKey): ByteArray {
        val payload = ByteArray(SHA1_DIGEST_INFO_PREFIX.size + token.size)
        System.arraycopy(SHA1_DIGEST_INFO_PREFIX, 0, payload, 0, SHA1_DIGEST_INFO_PREFIX.size)
        System.arraycopy(token, 0, payload, SHA1_DIGEST_INFO_PREFIX.size, token.size)
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, privateKey)
        return cipher.doFinal(payload)
    }

    /**
     * 按 Android `libcrypto_utils` `RSAPublicKey` 结构（524 字节小端）编码 2048-bit RSA 公钥。
     * 结构：`len(4) + n0inv(4) + n[64](256) + rr[64](256) + exponent(4) = 524 bytes`。
     */
    internal fun encodeAndroidRsaPublicKey(pub: RSAPublicKey): String {
        val rawStruct = encodeAndroidRsaStruct(pub)
        val b64 = Base64.encodeToString(rawStruct, Base64.NO_WRAP)
        return "$b64 nexttv@localhost"
    }

    internal fun encodeAndroidRsaStruct(pub: RSAPublicKey): ByteArray {
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n = pub.modulus
        val r = BigInteger.ONE.shiftLeft(2048)
        val rr = r.multiply(r).mod(n)
        val n0inv = r32.subtract(n.mod(r32).modInverse(r32)).mod(r32).toInt()

        val bb = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(64) // RSANUMWORDS for 2048-bit key
        bb.putInt(n0inv)
        var remN = n
        for (i in 0 until 64) {
            val pair = remN.divideAndRemainder(r32)
            bb.putInt(pair[1].toInt())
            remN = pair[0]
        }
        var remRR = rr
        for (i in 0 until 64) {
            val pair = remRR.divideAndRemainder(r32)
            bb.putInt(pair[1].toInt())
            remRR = pair[0]
        }
        bb.putInt(pub.publicExponent.toInt())
        return bb.array()
    }
}
