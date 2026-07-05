package com.xmobile.agent.executor

import android.content.Context
import android.util.Log
import java.io.File

object AdbKeyManager {
    private const val TAG = "AdbKeyManager"

    fun loadOrCreate(context: Context): AdbCrypto {
        val filesDir = context.filesDir
        val internalKey = File(filesDir, "adbkey")
        val savedPrivate = File(filesDir, "adb_key_private")
        val savedPublic = File(filesDir, "adb_key_public")

        // 1. 优先使用电脑 push 的密钥（与 PC 已授权密钥相同）
        importExternalKey(context, internalKey, savedPrivate, savedPublic)?.let { return it }

        // 2. 使用 App 内已保存的密钥
        AdbCrypto.loadPrivateKey(savedPrivate)?.let {
            Log.i(TAG, "Loaded saved ADB key")
            return it
        }

        // 3. 生成新密钥（首次连接时手机会弹出 RSA 授权框，需点「允许」）
        Log.w(TAG, "No PC adbkey found, generating new key. " +
            "Push PC key: adb push ~/.android/adbkey /sdcard/Android/data/com.xmobile.agent/files/adbkey")
        val crypto = AdbCrypto.generate()
        AdbCrypto.saveKeyPair(crypto, savedPrivate, savedPublic)
        return crypto
    }

    private fun importExternalKey(
        context: Context,
        dest: File,
        savedPrivate: File,
        savedPublic: File
    ): AdbCrypto? {
        val externalDir = context.getExternalFilesDir(null)
        val candidates = buildList {
            externalDir?.let { add(File(it, "adbkey")) }
            add(File("/sdcard/Android/data/${context.packageName}/files/adbkey"))
            add(File("/sdcard/Download/adbkey"))
            add(File("/storage/emulated/0/Download/adbkey"))
            add(dest)
        }
        for (src in candidates) {
            if (!src.exists()) {
                Log.d(TAG, "Key not found: ${src.absolutePath}")
                continue
            }
            val crypto = AdbCrypto.loadPrivateKey(src)
            if (crypto == null) {
                Log.w(TAG, "Failed to parse key: ${src.absolutePath}")
                continue
            }
            if (src != dest) {
                runCatching { src.copyTo(dest, overwrite = true) }
            }
            // 清除之前误生成的密钥，避免下次优先加载错误 key
            savedPrivate.delete()
            savedPublic.delete()
            Log.i(TAG, "Loaded ADB key from ${src.absolutePath}")
            return crypto
        }
        return null
    }
}
