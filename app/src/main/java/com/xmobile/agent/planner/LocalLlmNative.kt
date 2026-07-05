package com.xmobile.agent.planner

import android.util.Log

/**
 * llama.cpp JNI 桥接（libLlmNative.so）。
 * 若 native 库未编译或模型未部署，上层自动降级到规则引擎。
 */
object LocalLlmNative {

    private const val TAG = "LocalLlmNative"

    @Volatile
    private var libraryLoaded = false

    @Volatile
    private var loadAttempted = false

    fun ensureLoaded(): Boolean {
        if (libraryLoaded) return true
        if (loadAttempted) return false
        synchronized(this) {
            if (libraryLoaded) return true
            if (loadAttempted) return false
            loadAttempted = true
            try {
                System.loadLibrary("LlmNative")
                libraryLoaded = true
                Log.i(TAG, "libLlmNative.so loaded")
            } catch (e: UnsatisfiedLinkError) {
                Log.w(TAG, "libLlmNative.so not available, LLM disabled", e)
            }
        }
        return libraryLoaded
    }

    fun init(modelPath: String, nThreads: Int = 4): Long {
        if (!ensureLoaded()) return 0L
        return nativeInit(modelPath, nThreads)
    }

    fun infer(handle: Long, prompt: String, maxTokens: Int = 384): String {
        if (!ensureLoaded() || handle == 0L) return ""
        return nativeInfer(handle, prompt, maxTokens)
    }

    fun release(handle: Long) {
        if (!ensureLoaded() || handle == 0L) return
        nativeRelease(handle)
    }

    fun warmup(handle: Long) {
        if (!ensureLoaded() || handle == 0L) return
        nativeWarmup(handle)
    }

    private external fun nativeInit(modelPath: String, nThreads: Int): Long
    private external fun nativeInfer(handle: Long, prompt: String, maxTokens: Int): String
    private external fun nativeWarmup(handle: Long)
    private external fun nativeRelease(handle: Long)
}
