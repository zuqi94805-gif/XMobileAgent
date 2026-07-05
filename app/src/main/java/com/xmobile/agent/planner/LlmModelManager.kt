package com.xmobile.agent.planner

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * 管理 GGUF 模型文件路径。
 * 优先使用 App 专属目录，避免 APK 体积过大。
 */
object LlmModelManager {

    private const val TAG = "LlmModelManager"
    private const val MODEL_DIR = "llm"
    private const val MODEL_FILENAME = "planner.gguf"
    private const val ASSET_MODEL = "models/$MODEL_FILENAME"

    fun resolveModelPath(context: Context): String? {
        val destDir = File(context.getExternalFilesDir(null), MODEL_DIR)
        if (!destDir.exists()) destDir.mkdirs()
        val destFile = File(destDir, MODEL_FILENAME)

        if (destFile.exists() && destFile.length() > 1_000_000) {
            Log.i(TAG, "Using external model: ${destFile.absolutePath} (${destFile.length()} bytes)")
            return destFile.absolutePath
        }

        if (copyFromAssetsIfPresent(context, destFile)) {
            return destFile.absolutePath
        }

        Log.w(
            TAG,
            "Model not found. Push with:\n" +
                "adb push Qwen2.5-0.5B-Instruct-Q4_K_M.gguf " +
                "${destFile.absolutePath}"
        )
        return null
    }

    private fun copyFromAssetsIfPresent(context: Context, destFile: File): Boolean {
        return try {
            context.assets.open(ASSET_MODEL).use { input ->
                FileOutputStream(destFile).use { output -> input.copyTo(output) }
            }
            Log.i(TAG, "Copied model from assets to ${destFile.absolutePath}")
            true
        } catch (_: Exception) {
            false
        }
    }
}
