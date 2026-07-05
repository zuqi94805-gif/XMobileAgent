package com.xmobile.agent.executor

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * ADB Wire Protocol 客户端（含 RSA 认证）。
 */
class AdbSocketClient(
    private val host: String = "127.0.0.1",
    private val port: Int = 5555,
    private val crypto: AdbCrypto,
    private val connectTimeoutMs: Int = 8000,
    private val readTimeoutMs: Int = 15000
) {
    companion object {
        private const val TAG = "AdbSocketClient"
        private const val ADB_VERSION = 0x01000000
        private const val MAX_PAYLOAD = 4096

        private const val CMD_CNXN = 0x4e584e43
        private const val CMD_AUTH = 0x48545541
        private const val CMD_OPEN = 0x4e45504f
        private const val CMD_OKAY = 0x59414b4f
        private const val CMD_CLSE = 0x45534c43
        private const val CMD_WRTE = 0x45545257

        private const val AUTH_TOKEN = 1
        private const val AUTH_SIGNATURE = 2
        private const val AUTH_RSAPUBLICKEY = 3
    }

    private var socket: Socket? = null
    private var input: DataInputStream? = null
    private var output: DataOutputStream? = null
    private var localId = 0
    private var connected = false
    private var maxData = MAX_PAYLOAD

    val isConnected: Boolean get() = connected

    suspend fun connect(): Boolean = withContext(Dispatchers.IO) {
        try {
            disconnect()
            Log.i(TAG, "Connecting to $host:$port ...")
            val sock = Socket()
            sock.connect(InetSocketAddress(host, port), connectTimeoutMs)
            sock.tcpNoDelay = true
            sock.soTimeout = readTimeoutMs
            socket = sock
            input = DataInputStream(BufferedInputStream(sock.getInputStream()))
            output = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))

            sendMessage(CMD_CNXN, ADB_VERSION, MAX_PAYLOAD, "host::\u0000")
            Log.i(TAG, "CNXN sent, waiting auth response (timeout ${readTimeoutMs}ms)…")

            if (!performAuthHandshake()) {
                Log.e(TAG, "ADB auth handshake failed")
                disconnect()
                return@withContext false
            }

            Log.i(TAG, "Auth ok, verifying shell…")
            // 验证 shell 通道可用
            val ping = executeViaAdbProtocol("echo ok", timeoutMs = 8000)
            connected = ping.output.contains("ok", ignoreCase = true) || ping.receivedPayload
            if (connected) {
                Log.i(TAG, "ADB connected and verified at $host:$port")
            } else {
                Log.e(TAG, "ADB auth ok but shell test failed: output='${ping.output}' received=${ping.receivedPayload}")
            }
            connected
        } catch (e: java.net.SocketTimeoutException) {
            Log.e(TAG, "ADB connect timeout: ${e.message}. 请确认 adbd 已启动", e)
            disconnect()
            false
        } catch (e: java.net.ConnectException) {
            Log.e(TAG, "ADB connect refused: $host:$port — 请执行 adb tcpip 5555", e)
            disconnect()
            false
        } catch (e: Exception) {
            Log.e(TAG, "ADB connect failed: ${e.message}", e)
            disconnect()
            false
        }
    }

    private fun performAuthHandshake(): Boolean {
        var msg = readMessage("after CNXN")
        if (msg == null) {
            Log.e(TAG, "Auth: no response after CNXN (timeout ${readTimeoutMs}ms)")
            return false
        }
        if (msg.command == CMD_CNXN) {
            maxData = msg.arg1
            Log.i(TAG, "Auth: already authorized")
            return true
        }

        // 第一步：用私钥签名 token
        if (msg.command == CMD_AUTH && msg.arg0 == AUTH_TOKEN) {
            Log.i(TAG, "Auth: signing token (${msg.payload.size} bytes)")
            sendMessage(CMD_AUTH, AUTH_SIGNATURE, 0, crypto.signToken(msg.payload))
            msg = readMessage("after signature")
            if (msg == null) {
                Log.e(TAG, "Auth: timeout after signature")
                return false
            }
            if (msg.command == CMD_CNXN) {
                maxData = msg.arg1
                Log.i(TAG, "Auth: signature accepted (maxData=$maxData)")
                return true
            }
            Log.w(TAG, "Auth: signature rejected, cmd=0x${msg.command.toString(16)}")
        }

        // 第二步：签名失败或未授权，发送公钥（手机会弹出 RSA 授权框）
        Log.i(TAG, "Auth: sending RSA public key — 请在手机弹窗点「允许 USB 调试」")
        sendMessage(CMD_AUTH, AUTH_RSAPUBLICKEY, 0, crypto.adbPublicKeyPayload())
        msg = readMessage("after public key (waiting user Allow)")
        if (msg == null) {
            Log.e(TAG, "Auth: timeout waiting for Allow tap (${readTimeoutMs}ms)")
            return false
        }
        if (msg.command == CMD_CNXN) {
            maxData = msg.arg1
            Log.i(TAG, "Auth: public key accepted (maxData=$maxData)")
            return true
        }

        Log.e(TAG, "Auth failed, last cmd=0x${msg.command.toString(16)} arg0=${msg.arg0}")
        return false
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        try {
            input?.close()
            output?.close()
            socket?.close()
        } catch (_: Exception) {
        } finally {
            input = null
            output = null
            socket = null
            connected = false
        }
    }

    suspend fun shell(command: String): AdbResult = withContext(Dispatchers.IO) {
        if (!connected || socket?.isConnected != true || output == null) {
            return@withContext AdbResult(false, "", "ADB not connected")
        }
        executeViaAdbProtocol(command)
    }

    private fun executeViaAdbProtocol(command: String, timeoutMs: Int = 8000): AdbResult {
        try {
            val streamLocalId = ++localId
            sendMessage(CMD_OPEN, streamLocalId, 0, "shell:$command\u0000")

            val response = StringBuilder()
            var remoteId = -1
            var receivedPayload = false
            val deadline = System.currentTimeMillis() + timeoutMs

            while (System.currentTimeMillis() < deadline) {
                val msg = readMessage("shell:$command") ?: break
                val payloadHex = msg.payload.joinToString("") { "%02x".format(it) }
                Log.d(
                    TAG,
                    "shell[$streamLocalId] cmd=0x${msg.command.toString(16)} " +
                        "arg0=${msg.arg0} arg1=${msg.arg1} len=${msg.payload.size} hex=$payloadHex"
                )
                when (msg.command) {
                    CMD_OKAY -> {
                        if (msg.arg1 == streamLocalId && remoteId < 0) {
                            remoteId = msg.arg0
                        }
                    }
                    CMD_WRTE -> {
                        if (msg.arg1 == streamLocalId || msg.arg0 == remoteId) {
                            if (msg.payload.isNotEmpty()) {
                                receivedPayload = true
                                response.append(String(msg.payload, Charsets.ISO_8859_1))
                            }
                            val rid = if (remoteId >= 0) remoteId else msg.arg0
                            sendMessage(CMD_OKAY, streamLocalId, rid, "")
                        }
                    }
                    CMD_CLSE -> {
                        if (msg.arg1 == streamLocalId || msg.arg0 == remoteId) break
                    }
                }
            }

            val output = response.toString()
                .replace("\u0000", "")
                .trim()
            Log.d(TAG, "shell '$command' -> '$output' (receivedPayload=$receivedPayload)")
            return AdbResult(true, output, null, receivedPayload)
        } catch (e: Exception) {
            Log.e(TAG, "ADB shell failed: $command", e)
            return AdbResult(false, "", e.message, false)
        }
    }

    private fun sendMessage(command: Int, arg0: Int, arg1: Int, payload: String) {
        sendMessage(command, arg0, arg1, payload.toByteArray())
    }

    private fun sendMessage(command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        val out = output ?: return
        val checksum = payload.sumOf { it.toInt() and 0xFF }
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(command)
        header.putInt(arg0)
        header.putInt(arg1)
        header.putInt(payload.size)
        header.putInt(checksum)
        header.putInt(command.inv())
        out.write(header.array())
        if (payload.isNotEmpty()) out.write(payload)
        out.flush()
    }

    private data class AdbMessage(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray
    )

    private fun readMessage(phase: String = ""): AdbMessage? {
        val inp = input ?: return null
        return try {
            val header = ByteArray(24)
            inp.readFully(header)
            val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val command = buf.int
            val arg0 = buf.int
            val arg1 = buf.int
            val dataLength = buf.int
            buf.int
            buf.int

            val payload = if (dataLength > 0) {
                val data = ByteArray(dataLength)
                inp.readFully(data)
                data
            } else {
                ByteArray(0)
            }
            AdbMessage(command, arg0, arg1, payload)
        } catch (e: java.net.SocketTimeoutException) {
            Log.w(TAG, "readMessage timeout at [$phase] after ${readTimeoutMs}ms")
            null
        } catch (e: Exception) {
            Log.w(TAG, "readMessage failed at [$phase]: ${e.message}")
            null
        }
    }

    suspend fun tap(x: Int, y: Int): AdbResult = shell("input tap $x $y")

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 300): AdbResult =
        shell("input swipe $x1 $y1 $x2 $y2 $durationMs")

    suspend fun inputText(text: String): AdbResult {
        val escaped = text.replace(" ", "%s")
        return shell("input text $escaped")
    }

    suspend fun keyBack(): AdbResult = shell("input keyevent 4")

    suspend fun keyHome(): AdbResult = shell("input keyevent 3")

    suspend fun launchApp(packageName: String): AdbResult =
        shell("monkey -p $packageName -c android.intent.category.LAUNCHER 1")
}

data class AdbResult(
    val success: Boolean,
    val output: String,
    val error: String?,
    val receivedPayload: Boolean = false
)
