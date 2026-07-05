package com.xmobile.agent.ocr

import android.graphics.Bitmap
import android.graphics.Point
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * PaddleOCR Native 推理 JNI 桥接（对应 libNative.so）。
 */
class OCRPredictorNative(config: Config) {

    data class Config(
        var useOpencl: Int = 0,
        var cpuThreadNum: Int = 4,
        var cpuPower: String = "LITE_POWER_HIGH",
        var detModelFilename: String = "",
        var recModelFilename: String = "",
        var clsModelFilename: String = ""
    )

    private var nativePointer: Long = 0

    init {
        loadLibraries()
        nativePointer = try {
            init(
                config.detModelFilename,
                config.recModelFilename,
                config.clsModelFilename,
                config.useOpencl,
                config.cpuThreadNum,
                config.cpuPower
            )
        } catch (e: UnsatisfiedLinkError) {
            Log.e(TAG, "JNI init failed", e)
            0L
        }
        if (nativePointer == 0L) {
            Log.e(TAG, "OCR native init returned null pointer")
        } else {
            Log.i(TAG, "OCR predictor loaded, pointer=$nativePointer")
        }
    }

    fun isReady(): Boolean = nativePointer != 0L

    fun runImage(
        bitmap: Bitmap,
        maxSizeLen: Int = 960,
        runDet: Int = 1,
        runCls: Int = 0,
        runRec: Int = 1
    ): List<OcrResultModel> {
        if (nativePointer == 0L) return emptyList()
        val raw = forward(nativePointer, bitmap, maxSizeLen, runDet, runCls, runRec)
        return parseRawResults(raw)
    }

    fun destroy() {
        if (nativePointer != 0L) {
            release(nativePointer)
            nativePointer = 0L
        }
    }

    private fun parseRawResults(raw: FloatArray): List<OcrResultModel> {
        val results = mutableListOf<OcrResultModel>()
        var begin = 0
        while (begin < raw.size) {
            val pointNum = raw[begin].toInt()
            val wordNum = raw[begin + 1].toInt()
            var current = begin + 2

            val model = OcrResultModel()
            model.confidence = raw[current]
            current++

            for (i in 0 until pointNum) {
                val x = raw[current + i * 2].toInt()
                val y = raw[current + i * 2 + 1].toInt()
                model.points.add(Point(x, y))
            }
            current += pointNum * 2

            for (i in 0 until wordNum) {
                model.wordIndex.add(raw[current + i].toInt())
            }
            current += wordNum

            if (current + 1 < raw.size) {
                model.clsIdx = raw[current].toInt()
                model.clsConfidence = raw[current + 1]
            }

            results.add(model)
            begin = current + 2
        }
        return results
    }

    private external fun init(
        detModelPath: String,
        recModelPath: String,
        clsModelPath: String,
        useOpencl: Int,
        threadNum: Int,
        cpuMode: String
    ): Long

    private external fun forward(
        pointer: Long,
        originalImage: Bitmap,
        maxSizeLen: Int,
        runDet: Int,
        runCls: Int,
        runRec: Int
    ): FloatArray

    private external fun release(pointer: Long)

    companion object {
        private const val TAG = "OCRPredictorNative"
        private val isLoaded = AtomicBoolean(false)

        fun loadLibraries() {
            if (isLoaded.compareAndSet(false, true)) {
                System.loadLibrary("Native")
            }
        }
    }
}

/** 单条 OCR 识别结果 */
class OcrResultModel {
    val points = mutableListOf<Point>()
    val wordIndex = mutableListOf<Int>()
    var label: String = ""
    var confidence: Float = 0f
    var clsIdx: Int = -1
    var clsConfidence: Float = 0f

    fun boundingRect(): android.graphics.Rect {
        if (points.isEmpty()) return android.graphics.Rect()
        val xs = points.map { it.x }
        val ys = points.map { it.y }
        return android.graphics.Rect(
            xs.minOrNull() ?: 0,
            ys.minOrNull() ?: 0,
            xs.maxOrNull() ?: 0,
            ys.maxOrNull() ?: 0
        )
    }
}
